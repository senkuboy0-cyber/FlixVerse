package com.anivortex

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** what the provider hands from load() to loadLinks() */
data class AniVortexPlayData(
    val titleId: Int,
    val episodeId: Int? = null,
    val isMovie: Boolean = false
)

class AniVortexProvider : MainAPI() {
    override var mainUrl = AniVortexApi.API
    override var name = "AniVortex"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    /**
     * mainPage data formats:
     *   "home|movie_series|recent_movies"  - a home section of a catalog
     *   "home|anime|latest_anime"
     *   "ott|netflix"                       - an ott platform list (cursor paginated)
     */
    override val mainPage = mainPageOf(
        "home|movie_series|recent_movies" to "Recently Added Movies",
        "home|movie_series|recent_series" to "Recently Added Series",
        "home|movie_series|horror_movies" to "Horror Movies",
        "home|movie_series|comedy_movies" to "Comedy Movies",
        "ott|netflix" to "Netflix",
        "home|anime|latest_anime" to "Latest Anime"
    )

    companion object {
        /**
         * Cursor pagination of the ott title lists. CloudStream pages with
         * integers, the API with cursors: page 1 needs no cursor; every
         * fetched page's next_cursor becomes the cursor of the next page.
         * (data -> page -> cursor-to-fetch-that-page)
         * Mainpage sections load concurrently, hence the concurrent map.
         */
        private val ottCursors =
            java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<Int, String>>()

        /** numeric pixel quality of a playback source ("1080,720,480" -> 1080) */
        private fun qualityOf(quality: String?): Int {
            if (quality.isNullOrBlank()) return Qualities.Unknown.value
            val best = Regex("""(\d{3,4})""").findAll(quality).mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()
            return best ?: Qualities.Unknown.value
        }

        /** the poster of a card: poster first, then the backdrop */
        private fun AniVortexApi.Card.poster(): String? =
            posterUrl ?: backdropUrl
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        val items: List<SearchResponse>
        var hasMore = false
        when (parts.firstOrNull()) {
            "ott" -> {
                val slug = parts.getOrNull(1) ?: "netflix"
                val result = ottPage(request.data, slug, page)
                items = result.first
                hasMore = result.second
            }
            else -> {
                val catalog = parts.getOrNull(1) ?: "movie_series"
                val sectionKey = parts.getOrNull(2) ?: ""
                items = AniVortexApi.home(catalog)
                    .firstOrNull { it.key.equals(sectionKey, ignoreCase = true) }
                    ?.items.orEmpty()
                    .mapNotNull { it.toSearch() }
                // home sections are fixed lists - no pagination
                hasMore = false
            }
        }
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    /**
     * One integer page of an ott platform list. Cursors are walked
     * sequentially (page 1 needs none); a jump to an unknown page walks from
     * the closest known one, so sequential browsing stays a single request.
     */
    private suspend fun ottPage(data: String, slug: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val cursors = ottCursors.getOrPut(data) {
            java.util.concurrent.ConcurrentHashMap<Int, String>()
        }

        var cursor = cursors[page]
        if (cursor == null && page > 1) {
            // find the furthest page below this one that we already know
            var known = page - 1
            while (known > 1 && !cursors.containsKey(known)) known--
            // walk the missing pages silently
            for (p in known until page) {
                val walk = AniVortexApi.ottTitles(slug, cursors[p]) ?: return emptyList<SearchResponse>() to false
                val next = walk.nextCursor ?: return emptyList<SearchResponse>() to false
                cursors[p + 1] = next
            }
            cursor = cursors[page] ?: return emptyList<SearchResponse>() to false
        }

        val result = AniVortexApi.ottTitles(slug, cursor) ?: return emptyList<SearchResponse>() to false
        val items = result.items.mapNotNull { it.toSearch() }
        if (result.hasMore) {
            result.nextCursor?.let { cursors[page + 1] = it }
        } else {
            cursors.remove(page + 1)
        }
        return items to result.hasMore
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank() || page > 1) return newSearchResponseList(emptyList(), false)
        val items = AniVortexApi.search(query).mapNotNull { it.toSearch() }.distinctBy { it.url }
        // the search endpoint has no pagination
        return newSearchResponseList(items, false)
    }

    /** one catalog card -> search response */
    private fun AniVortexApi.Card.toSearch(): SearchResponse? {
        val href = "$mainUrl/titles/$id"
        val poster = poster()
        return when (contentType?.lowercase()) {
            "anime" -> newTvSeriesSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(rating)
            }
            "anime_movie" -> newMovieSearchResponse(title, href, TvType.AnimeMovie) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(rating)
            }
            "series" -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(rating)
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(rating)
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val id = Regex("""/titles/(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw ErrorLoadingException("bad url: $url")
        val detail = AniVortexApi.title(id) ?: throw ErrorLoadingException("no details")

        val title = detail.title
        val score = Score.from10(detail.rating)
        val recs = detail.recommendations.mapNotNull { it.toSearch() }.filter { it.url != url }
        val actors = detail.cast.mapNotNull { c ->
            ActorData(Actor(c.name, c.profileUrl), roleString = c.character)
        }

        // TMDB enrichment: artwork (backdrop / logo / poster fallback),
        // overview, age rating, rating, duration
        val isSeries = detail.contentType == "anime" || detail.contentType == "series"
        val tmdb = Tmdb.resolve(title, detail.year, isMovie = !isSeries)

        val poster = detail.posterUrl ?: tmdb?.poster
        val backdrop = detail.backdropUrl ?: tmdb?.backdrop
        val plot = tmdb?.overview ?: detail.overview
        val contentRating = tmdb?.certification ?: if (detail.isAdult) "18+" else null
        val finalScore = tmdb?.rating?.let { Score.from10(it) } ?: score

        val seasons = if (isSeries) AniVortexApi.watch(id) else emptyList()

        return if (isSeries && seasons.isNotEmpty()) {
            // every season's episodes, each season's released episodes only
            // (the api lists announced-but-unreleased slots with empty
            // available_servers; a season with none of them released keeps
            // everything so the series is never empty)
            val episodes = seasons.sortedBy { it.seasonNumber }.flatMap { season ->
                val siteEps = AniVortexApi.allEpisodes(season.id)
                val shown = siteEps.filter { it.hasServers }.ifEmpty { siteEps }
                val seasonNumber = season.seasonNumber
                // TMDB episode metadata (title / description / air date / still)
                val tmdbEps = tmdb?.id?.let { Tmdb.episodes(it, shown.map { it.seasonNumber }.distinct()) } ?: emptyMap()
                shown.sortedBy { it.episodeNumber }.mapNotNull { ep ->
                    val meta = tmdbEps[seasonNumber to ep.episodeNumber]
                    newEpisode(AniVortexPlayData(id, ep.id, isMovie = false).toJson()) {
                        this.season = ep.seasonNumber
                        this.episode = ep.episodeNumber
                        this.name = meta?.name ?: ep.title
                        this.description = meta?.description ?: ep.description
                        this.posterUrl = ep.thumbnailUrl ?: meta?.still
                        meta?.airDate?.let { addDate(it) }
                    }
                }
            }
            val type = if (detail.contentType == "anime") TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.logoUrl = tmdb?.logo
                this.year = detail.year
                this.plot = plot
                this.score = finalScore
                this.tags = detail.genres.takeIf { it.isNotEmpty() }
                this.actors = actors.takeIf { it.isNotEmpty() }
                this.duration = tmdb?.duration
                this.recommendations = recs
                this.contentRating = contentRating
            }
        } else {
            val type = if (detail.contentType == "anime_movie") TvType.AnimeMovie else TvType.Movie
            newMovieLoadResponse(title, url, type, AniVortexPlayData(id, isMovie = true).toJson()) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.logoUrl = tmdb?.logo
                this.year = detail.year
                this.plot = plot
                this.score = finalScore
                this.tags = detail.genres.takeIf { it.isNotEmpty() }
                this.actors = actors.takeIf { it.isNotEmpty() }
                this.duration = tmdb?.duration
                this.recommendations = recs
                this.contentRating = contentRating
            }
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val playData = runCatching { parseJson<AniVortexPlayData>(data) }.getOrNull() ?: return false
        // playback urls are time-limited: always fetched fresh here
        val playback = AniVortexApi.playback(playData.titleId, playData.episodeId) ?: return false
        val serverName = playback.serverName ?: "AniVortex"

        val seenUrls = HashSet<String>()
        for (language in playback.languages) {
            val langLabel = language.name?.trim()?.takeIf { it.isNotBlank() }
                ?: language.code?.uppercase().orEmpty()

            // 1) stream sources (dash / mp4)
            for (source in language.sources) {
                val url = source.url
                if (!seenUrls.add(url)) continue
                val format = source.format?.lowercase().orEmpty()
                val type = when {
                    format.contains("dash") || url.contains(".mpd") -> ExtractorLinkType.DASH
                    format.contains("m3u8") || format.contains("hls") || url.contains(".m3u8") -> ExtractorLinkType.M3U8
                    else -> ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(serverName, "$serverName · $langLabel", url, type) {
                        this.quality = qualityOf(source.quality)
                        if (source.headers.isNotEmpty()) this.headers = source.headers
                    }
                )
            }

            // 2) download options (mp4, per quality)
            for (download in language.downloadOptions) {
                val url = download.url
                if (!seenUrls.add(url)) continue
                val qualityLabel = download.quality?.trim().orEmpty()
                val label = if (langLabel.isBlank()) "$serverName $qualityLabel"
                else "$serverName · $langLabel $qualityLabel".trim()
                callback(
                    newExtractorLink(serverName, label, url, ExtractorLinkType.VIDEO) {
                        this.quality = qualityOf(download.quality)
                        if (download.headers.isNotEmpty()) this.headers = download.headers
                    }
                )
            }
        }

        // 3) subtitles (signed srt urls on the CDN, plain GET)
        for (subtitle in playback.subtitles) {
            val lang = subtitle.languageName
                ?: subtitle.languageCode?.uppercase().orEmpty().ifBlank { "Sub" }
            runCatching { subtitleCallback(SubtitleFile(lang, subtitle.url)) }
        }
        return true
    }

    // ─────────────────────────────────────────────────────────────
    // TMDB enrichment (same file, per the extension's layout).
    //
    // Search rules:
    //  1. Search with the year (primary_release_year / first_air_date_year);
    //     when nothing comes back, search again with the name only.
    //  2. Only results whose name matches the title exactly (case ignored,
    //     accents folded) are accepted - a year match alone is never enough.
    //  3. Pick from the exact-name results:
    //     exact year -> within +/- 1 year -> a single exact-name result ->
    //     nothing.
    //
    // Backdrop language order: null -> en -> hi -> bn -> any.
    // Logo: en -> null -> hi -> bn -> any. SVG logos are never used.
    // ─────────────────────────────────────────────────────────────

    private object Tmdb {
        private const val API = "https://api.tmdb.org/3"
        private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
        private const val IMG = "https://image.tmdb.org/t/p/original"

        /** what TMDB adds to the details page */
        data class Metadata(
            val id: Int,
            val backdrop: String?,
            val logo: String?,
            val poster: String?,
            val overview: String?,
            val rating: Double?,
            val duration: Int?,
            val certification: String?
        )

        /** what TMDB adds to one episode */
        data class EpisodeMeta(
            val name: String?,
            val description: String?,
            val still: String?,
            val airDate: String?
        )

        /** comparison form: lowercase, single spaces, plain quotes, accents folded */
        private fun norm(s: String?): String? {
            val raw = s?.trim()?.replace(Regex("\\s+"), " ")
                ?.replace('’', '\'')?.replace('‘', '\'')?.lowercase() ?: return null
            return java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
        }

        private fun JSONObject.yearOf(): Int? =
            (optString("release_date").ifBlank { optString("first_air_date") })
                .take(4).toIntOrNull()

        /** exact name match against title / name / original_title / original_name */
        private fun JSONObject.sameName(query: String): Boolean {
            val n = norm(query) ?: return false
            return listOf("title", "name", "original_title", "original_name")
                .any { norm(optString(it)) == n }
        }

        /** search results of one query, or null when the call failed */
        private suspend fun search(query: String, year: Int?, type: String): List<JSONObject>? {
            if (query.isBlank()) return null
            val encoded = URLEncoder.encode(query, "UTF-8")
            val yearParam = when {
                year == null -> ""
                type == "movie" -> "&primary_release_year=$year"
                else -> "&first_air_date_year=$year"
            }
            val text = runCatching {
                app.get("$API/search/$type?api_key=$KEY&query=$encoded$yearParam&include_adult=false").text
            }.getOrNull() ?: return null
            val results = runCatching { JSONObject(text).optJSONArray("results") }.getOrNull()
            return (0 until (results?.length() ?: 0)).mapNotNull { results?.optJSONObject(it) }
        }

        /**
         * Resolve one title with the strict search rules; null when TMDB
         * has no acceptable match.
         */
        suspend fun resolve(title: String, year: Int?, isMovie: Boolean): Metadata? {
            return try {
                val type = if (isMovie) "movie" else "tv"
                // step 1: with the year first, then the name only
                var results = search(title, year, type).orEmpty()
                if (results.isEmpty()) results = search(title, null, type).orEmpty()

                // step 2: exact name filter (mandatory)
                val exact = results.filter { it.sameName(title) }
                if (exact.isEmpty()) return null

                // step 3: the year ladder
                val pick = when {
                    year == null -> exact.singleOrNull()
                    else -> exact.firstOrNull { it.yearOf() == year }
                        ?: exact.firstOrNull { (it.yearOf() ?: 0).let { r -> kotlin.math.abs(r - year) <= 1 } }
                        ?: exact.singleOrNull()
                } ?: return null

                val id = pick.optInt("id", 0)
                if (id <= 0) return null
                fetchDetails(id, type)
            } catch (_: Exception) {
                null
            }
        }

        /** details + images + ratings; backdrop/logo by language order, never svg */
        private suspend fun fetchDetails(id: Int, type: String): Metadata? {
            val ratingsPart = if (type == "movie") "release_dates" else "content_ratings"
            val text = runCatching {
                app.get(
                    "$API/$type/$id?api_key=$KEY&append_to_response=images,$ratingsPart" +
                        "&include_image_language=en,hi,bn,null"
                ).text
            }.getOrNull() ?: return null
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return null

            val images = root.optJSONObject("images")
            val backdrop = pickImage(images?.optJSONArray("backdrops"), nullsFirst = true)
            val logo = pickImage(images?.optJSONArray("logos"), nullsFirst = false)
            val poster = root.optString("poster_path").takeIf { it.isNotBlank() }?.let { "$IMG$it" }

            val certification = if (type == "movie") {
                root.optJSONObject("release_dates")?.optJSONArray("results")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }.orEmpty().let { list ->
                    (list.firstOrNull { it.optString("iso_3166_1") == "US" }
                        ?: list.firstOrNull { it.optString("iso_3166_1") == "IN" })
                        ?.optJSONArray("release_dates")?.optJSONObject(0)
                        ?.optString("certification")?.takeIf { it.isNotBlank() }
                }
            } else {
                root.optJSONObject("content_ratings")?.optJSONArray("results")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }.orEmpty().let { list ->
                    (list.firstOrNull { it.optString("iso_3166_1") == "US" }
                        ?: list.firstOrNull { it.optString("iso_3166_1") == "IN" })
                        ?.optString("rating")?.takeIf { it.isNotBlank() }
                }
            }

            val duration = root.optInt("runtime").takeIf { it > 0 }
                ?: root.optJSONArray("episode_run_time")?.optInt(0)?.takeIf { it > 0 }

            return Metadata(
                id,
                backdrop,
                logo,
                poster,
                root.optString("overview").takeIf { it.isNotBlank() },
                root.optDouble("vote_average").takeIf { !it.isNaN() && it > 0 },
                duration,
                certification
            )
        }

        /**
         * One image entry by language priority. Backdrop: null -> en -> hi ->
         * bn -> any; logo: en -> null -> hi -> bn -> any. SVGs are skipped.
         */
        private fun pickImage(list: JSONArray?, nullsFirst: Boolean): String? {
            list ?: return null
            val items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                .filter { it.optString("file_path").isNotBlank() && !it.optString("file_path").endsWith(".svg", true) }
            if (items.isEmpty()) return null
            val order = if (nullsFirst) listOf(null, "en", "hi", "bn") else listOf("en", null, "hi", "bn")
            val chosen = order.firstNotNullOfOrNull { l -> items.firstOrNull { l == null || it.optString("iso_639_1") == l } }
                ?: items.first()
            return chosen.optString("file_path").takeIf { it.isNotBlank() }?.let { "$IMG$it" }
        }

        /**
         * Episode title / description / still / air date keyed by
         * (season, episode). Only the seasons the site lists are fetched.
         */
        suspend fun episodes(tvId: Int, seasons: List<Int>): Map<Pair<Int, Int>, EpisodeMeta> {
            if (seasons.isEmpty()) return emptyMap()
            return try {
                val map = HashMap<Pair<Int, Int>, EpisodeMeta>()
                seasons.distinct().forEach { s ->
                    val text = runCatching {
                        app.get("$API/tv/$tvId/season/$s?api_key=$KEY").text
                    }.getOrNull() ?: return@forEach
                    val eps = runCatching { JSONObject(text).optJSONArray("episodes") }.getOrNull()
                        ?: return@forEach
                    for (i in 0 until eps.length()) {
                        val e = eps.optJSONObject(i) ?: continue
                        val n = e.optInt("episode_number", -1)
                        if (n <= 0) continue
                        map[s to n] = EpisodeMeta(
                            e.optString("name").takeIf { it.isNotBlank() },
                            e.optString("overview").takeIf { it.isNotBlank() },
                            e.optString("still_path").takeIf { it.isNotBlank() }?.let { "$IMG$it" },
                            e.optString("air_date").takeIf { it.isNotBlank() }
                        )
                    }
                }
                map
            } catch (_: Exception) {
                emptyMap()
            }
        }
    }
}
