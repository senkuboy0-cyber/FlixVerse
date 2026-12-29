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
    val episodeId: Int? = null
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
     *   "ott|netflix"                       - an ott platform title list (cursor paginated)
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
                val home = AniVortexApi.home(catalog)
                items = home?.sections
                    ?.firstOrNull { it.key.equals(sectionKey, ignoreCase = true) }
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
        var walkFrom = 1
        if (cursor == null && page > 1) {
            // find the furthest page below this one that we already know
            var known = page - 1
            while (known > 1 && !cursors.containsKey(known)) known--
            walkFrom = known
            // walk the missing pages silently
            for (p in walkFrom until page) {
                val walk = AniVortexApi.ottTitles(slug, cursors[p]) ?: return emptyList<SearchResponse>() to false
                val next = walk.page?.nextCursor?.takeIf { it.isNotBlank() } ?: return emptyList<SearchResponse>() to false
                cursors[p + 1] = next
            }
            cursor = cursors[page] ?: return emptyList<SearchResponse>() to false
        }

        val result = AniVortexApi.ottTitles(slug, cursor) ?: return emptyList<SearchResponse>() to false
        val items = result.items.orEmpty().mapNotNull { it.toSearch() }
        val hasMore = result.page?.hasMore == true &&
            !result.page?.nextCursor.isNullOrBlank()
        if (hasMore) {
            result.page?.nextCursor?.let { cursors[page + 1] = it }
        } else {
            cursors.remove(page + 1)
        }
        return items to hasMore
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank() || page > 1) return newSearchResponseList(emptyList(), false)
        val res = AniVortexApi.search(query) ?: return newSearchResponseList(emptyList(), false)
        val items = res.items.orEmpty().mapNotNull { it.toSearch() }.distinctBy { it.url }
        // the search endpoint has no pagination
        return newSearchResponseList(items, false)
    }

    /** one catalog card -> search response */
    private fun CatalogItem.toSearch(): SearchResponse? {
        val id = id ?: return null
        val title = title?.trim()?.takeIf { it.isNotBlank() } ?: originalTitle?.trim() ?: return null
        val url = "$mainUrl/titles/$id"
        return when (contentType) {
            "anime" -> newTvSeriesSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = posterUrl?.takeIf { it.isNotBlank() }
                this.year = releaseYear
                this.score = Score.from10(rating)
            }
            "anime_movie" -> newMovieSearchResponse(title, url, TvType.AnimeMovie) {
                this.posterUrl = posterUrl?.takeIf { it.isNotBlank() }
                this.year = releaseYear
                this.score = Score.from10(rating)
            }
            "series" -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = posterUrl?.takeIf { it.isNotBlank() }
                this.year = releaseYear
                this.score = Score.from10(rating)
            }
            else -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = posterUrl?.takeIf { it.isNotBlank() }
                this.year = releaseYear
                this.score = Score.from10(rating)
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val id = Regex("""/titles/(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw ErrorLoadingException("bad url: $url")
        val detail = AniVortexApi.title(id) ?: throw ErrorLoadingException("no details")

        val title = detail.title?.trim()?.takeIf { it.isNotBlank() }
            ?: detail.originalTitle?.trim().orEmpty()
        val plot = detail.overview?.trim()?.takeIf { it.isNotBlank() }
        val poster = detail.posterUrl?.takeIf { it.isNotBlank() }
        val backdrop = detail.backdropUrl?.takeIf { it.isNotBlank() }
        val score = Score.from10(detail.rating)
        val recs = detail.recommendations.orEmpty().mapNotNull { it.toSearch() }.filter { it.url != url }

        val isSeries = detail.contentType == "anime" || detail.contentType == "series"
        val seasons = if (isSeries) AniVortexApi.watch(id)?.seasons.orEmpty() else emptyList()

        return if (isSeries && seasons.isNotEmpty()) {
            // every season's episodes (each season walks its cursor pages)
            val episodes = seasons.sortedBy { it.seasonNumber ?: 0 }.flatMap { season ->
                val seasonNumber = season.seasonNumber ?: 1
                AniVortexApi.allEpisodes(season.id ?: return@flatMap emptyList())
                    .sortedBy { it.episodeNumber ?: 0 }
                    .mapNotNull { ep ->
                        val epId = ep.id ?: return@mapNotNull null
                        newEpisode(AniVortexPlayData(id, epId).toJson()) {
                            this.season = ep.seasonNumber ?: seasonNumber
                            this.episode = ep.episodeNumber ?: 0
                            this.name = ep.title?.takeIf { it.isNotBlank() }
                            this.description = ep.description?.takeIf { it.isNotBlank() }
                            this.posterUrl = ep.thumbnailUrl?.takeIf { it.isNotBlank() }
                        }
                    }
            }
            val type = if (detail.contentType == "anime") TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = detail.releaseYear
                this.plot = plot
                this.score = score
                this.recommendations = recs
                this.contentRating = if (detail.isAdult == true) "18+" else null
            }
        } else {
            val type = if (detail.contentType == "anime_movie") TvType.AnimeMovie else TvType.Movie
            newMovieLoadResponse(title, url, type, AniVortexPlayData(id).toJson()) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = detail.releaseYear
                this.plot = plot
                this.score = score
                this.recommendations = recs
                this.contentRating = if (detail.isAdult == true) "18+" else null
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
        val server = playback.server ?: return false
        val serverName = server.name?.takeIf { it.isNotBlank() } ?: "AniVortex"

        val seenUrls = HashSet<String>()
        for (language in server.languages.orEmpty()) {
            val langLabel = language.name?.trim()?.takeIf { it.isNotBlank() }
                ?: language.code?.uppercase().orEmpty()

            // 1) stream sources (dash / mp4)
            for (source in language.playback?.sources.orEmpty()) {
                val url = source.url?.takeIf { it.startsWith("http") } ?: continue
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
                        source.headers?.takeIf { it.isNotEmpty() }?.let { this.headers = it }
                    }
                )
            }

            // 2) download options (mp4, per quality)
            for (download in language.downloadOptions.orEmpty()) {
                val url = download.url?.takeIf { it.startsWith("http") } ?: continue
                if (!seenUrls.add(url)) continue
                val qualityLabel = download.quality?.trim().orEmpty()
                val label = if (langLabel.isBlank()) "$serverName $qualityLabel"
                else "$serverName · $langLabel $qualityLabel".trim()
                callback(
                    newExtractorLink(serverName, label, url, ExtractorLinkType.VIDEO) {
                        this.quality = qualityOf(download.quality)
                        download.headers?.takeIf { it.isNotEmpty() }?.let { this.headers = it }
                    }
                )
            }
        }

        // 3) subtitles (signed srt urls on the CDN, plain GET)
        for (subtitle in server.subtitles.orEmpty()) {
            val url = subtitle.url?.takeIf { it.startsWith("http") } ?: continue
            val lang = subtitle.languageName?.trim()?.takeIf { it.isNotBlank() }
                ?: subtitle.languageCode?.uppercase().orEmpty().ifBlank { "Sub" }
            runCatching { subtitleCallback(SubtitleFile(lang, url)) }
        }
        return true
    }
}
