package com.anivortex

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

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

        // TMDB enrichment: artwork (poster / backdrop / logo), overview,
        // age rating, genres, actors, rating
        val isSeries = detail.contentType == "anime" || detail.contentType == "series"
        val tmdb = AniVortexTmdb.fetchMetadata(
            title, detail.originalTitle, detail.year, isMovie = !isSeries
        )

        val poster = detail.posterUrl ?: tmdb.posterUrl
        val backdrop = detail.backdropUrl ?: tmdb.backdropUrl
        val plot = tmdb.overview ?: detail.overview
        val genres = (detail.genres.ifEmpty { tmdb.genres.orEmpty() }).takeIf { it.isNotEmpty() }
        val contentRating = tmdb.contentRating ?: if (detail.isAdult) "18+" else null
        val finalScore = tmdb.rating?.let { Score.from10(it) } ?: score
        val finalActors = actors.ifEmpty { tmdb.actors.orEmpty() }

        val seasons = if (isSeries) AniVortexApi.watch(id) else emptyList()

        return if (isSeries && seasons.isNotEmpty()) {
            // every season's episodes (each season walks its cursor pages)
            val episodes = seasons.sortedBy { it.seasonNumber }.flatMap { season ->
                AniVortexApi.allEpisodes(season.id)
                    .sortedBy { it.episodeNumber }
                    .mapNotNull { ep ->
                        newEpisode(AniVortexPlayData(id, ep.id, isMovie = false).toJson()) {
                            this.season = ep.seasonNumber
                            this.episode = ep.episodeNumber
                            this.name = ep.title
                            this.description = ep.description
                            this.posterUrl = ep.thumbnailUrl
                        }
                    }
            }
            val type = if (detail.contentType == "anime") TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.logoUrl = tmdb.logoUrl
                this.year = detail.year
                this.plot = plot
                this.score = finalScore
                this.tags = genres
                this.actors = finalActors
                this.duration = tmdb.duration
                this.recommendations = recs
                this.contentRating = contentRating
            }
        } else {
            val type = if (detail.contentType == "anime_movie") TvType.AnimeMovie else TvType.Movie
            newMovieLoadResponse(title, url, type, AniVortexPlayData(id, isMovie = true).toJson()) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.logoUrl = tmdb.logoUrl
                this.year = detail.year
                this.plot = plot
                this.score = finalScore
                this.tags = genres
                this.actors = finalActors
                this.duration = tmdb.duration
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
}
