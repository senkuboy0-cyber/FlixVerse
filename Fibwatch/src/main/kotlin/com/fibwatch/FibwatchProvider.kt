package com.fibwatch

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import java.net.URLDecoder
import java.net.URLEncoder

/** Everything loadLinks needs: the site of the network + the video_id on it. */
data class VideoRef(val site: String, val videoId: String)

/**
 * Fibwatch (fibwatch.art) - movies, webseries and natok of the Bangla / Hindi library,
 * plus the network's Drama site (fibdrama.top). Content comes from the same private API
 * the official Android app uses (form POSTs + server_key); see FibwatchApi.
 *
 * Sections are the six requested categories; fibdrama powers the Drama section.
 * TMDB (4 rotating keys, see FibwatchTmdb) supplies the poster on the main page,
 * search and recommendations, and the poster / backdrop / logo on the detail page.
 * The app always shows the full site title - titles are only cleaned for TMDB lookups.
 */
class FibwatchProvider : MainAPI() {
    override var mainUrl = "https://fibwatch.art"
    override var name = "Fibwatch"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    // section data = "siteId|categoryKey"
    override val mainPage = mainPageOf(
        "fibwatch|1" to "Bangli-Kolkata Movies",
        "fibwatch|852" to "Bangla Dubbed",
        "fibwatch|3" to "Webseries",
        "fibwatch|4" to "Hindi Movies",
        "fibwatch|5" to "Hindi-Dubbed Movies",
        "fibdrama|1" to "Drama",
    )

    /** AsianDrama for the drama site, TvSeries everywhere else. */
    private fun seriesType(site: FibSite): TvType =
        if (site.id == FibwatchApi.FIBDRAMA.id) TvType.AsianDrama else TvType.TvSeries

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (siteId, category) = request.data.split("|", limit = 2)
        val site = FibwatchApi.siteById(siteId)
        val data = runCatching { FibwatchApi.listCategory(site, category, page) }.getOrNull()

        val items = data?.items.orEmpty()
            .filter { !it.videoId.isNullOrBlank() && !it.title.isNullOrBlank() }
        // TMDB poster per card; falls back to the site thumbnail
        val art = items.amap { FibwatchTmdb.artwork(it.title!!, FibwatchTmdb.looksLikeSeries(it.title!!)) }
        val list = items.mapIndexedNotNull { i, item -> item.toSearch(site, art.getOrNull(i)?.poster) }

        val hasMore = list.isNotEmpty() && (data?.pages ?: 0) > page
        return newHomePageResponse(HomePageList(request.name, list), hasMore)
    }

    // ---------------- Search ----------------

    /** Both sites of the network are searched and the results merged page by page. */
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = FibwatchApi.SITES.amap { site ->
            site to runCatching { FibwatchApi.search(site, query, page) }.getOrNull()
        }
        val items = data.flatMap { (site, d) ->
            d?.items.orEmpty()
                .filter { !it.videoId.isNullOrBlank() && !it.title.isNullOrBlank() }
                .map { site to it }
        }
        val art = items.amap { (_, item) ->
            FibwatchTmdb.artwork(item.title!!, FibwatchTmdb.looksLikeSeries(item.title!!))
        }
        val list = items.mapIndexedNotNull { i, (site, item) ->
            item.toSearch(site, art.getOrNull(i)?.poster)
        }.distinctBy { it.url }

        val hasMore = data.any { (_, d) -> (d?.pages ?: 0) > page } && list.isNotEmpty()
        return newSearchResponseList(list, hasMore)
    }

    /**
     * Detail url: "$mainUrl/watch/{siteId}/{videoId}?t={list title}".
     * It starts with http so CloudStream's url fixing never touches it.
     */
    private fun detailUrl(site: FibSite, videoId: String, title: String): String =
        "$mainUrl/watch/${site.id}/$videoId?t=" + URLEncoder.encode(title, "UTF-8")

    private fun FeedItem.toSearch(site: FibSite, tmdbPoster: String?): SearchResponse? {
        val videoId = videoId?.trim().orEmpty().ifBlank { return null }
        val title = title?.trim().orEmpty().ifBlank { return null }
        val url = detailUrl(site, videoId, title)
        val poster = tmdbPoster ?: thumbnail?.takeIf { it.isNotBlank() }
        val year = FibwatchTmdb.titleYear(title)
        return if (FibwatchTmdb.looksLikeSeries(title)) {
            newTvSeriesSearchResponse(title, url, seriesType(site)) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val match = Regex("""/watch/([a-z]+)/([A-Za-z0-9]+)""").find(url)
            ?: error("Not a Fibwatch detail url: $url")
        val site = FibwatchApi.siteById(match.groupValues[1])
        val videoId = match.groupValues[2]
        val listTitle = runCatching {
            URLDecoder.decode(Regex("[?&]t=(.*)$").find(url)?.groupValues?.get(1).orEmpty(), "UTF-8")
        }.getOrDefault("")

        val video = FibwatchApi.video(site, videoId) ?: error("Video not found")

        // the app shows the full site title (list title preferred; the video endpoint
        // only appends the quality). Titles are cleaned exclusively for TMDB lookups.
        val title = listTitle.ifBlank {
            video.title?.trim().orEmpty().ifBlank { "Video $videoId" }
        }
        val plot = video.description?.trim()?.takeIf { it.isNotBlank() && it != video.title }
        val sitePoster = video.thumbnail?.takeIf { it.isNotBlank() }

        // recommendations with their own TMDB posters
        val related = video.related.orEmpty()
            .filter { !it.videoId.isNullOrBlank() && !it.title.isNullOrBlank() }
        val relatedArt = related.amap { FibwatchTmdb.artwork(it.title!!, FibwatchTmdb.looksLikeSeries(it.title!!)) }
        val recs = related.mapIndexedNotNull { i, item ->
            item.toSearch(site, relatedArt.getOrNull(i)?.poster)
        }.filter { it.url != url }

        // episodes from the switcher (empty for movies)
        val episodes = parseEpisodes(
            runCatching { FibwatchApi.switchers(site, videoId) }.getOrNull()?.episodes.orEmpty()
        )
        val isSeries = episodes.isNotEmpty() || FibwatchTmdb.looksLikeSeries(title)
        val art = FibwatchTmdb.artwork(title, isSeries)
        val poster = art.poster ?: sitePoster
        val year = FibwatchTmdb.titleYear(title)

        if (episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(
                title, url, seriesType(site),
                episodes.map { ep ->
                    newEpisode(VideoRef(site.id, ep.videoId).toJson()) {
                        this.season = ep.season
                        this.episode = ep.episode
                        this.name = ep.name
                    }
                },
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = art.backdrop
                this.logoUrl = art.logo
                this.year = year
                this.plot = plot
                this.recommendations = recs
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, VideoRef(site.id, videoId).toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.recommendations = recs
        }
    }

    /** One entry of the episode switcher after parsing. */
    private data class EpisodeEntry(
        val season: Int,
        val episode: Int,
        /** set only for packs, e.g. "E01-E05" or the raw season-pack label */
        val name: String?,
        val videoId: String,
    )

    /**
     * Switcher labels come in four shapes (live tested):
     *   "S01E10"      -> season 1, episode 10
     *   "E01"         -> season 1, episode 1
     *   "E01-05"      -> season 1, one pack holding episodes 1-5 (kept as a single entry)
     *   "S01 Bengali" -> a whole-season pack; kept only when that season has no single episodes,
     *                    so "Dark S03 English" still shows while S01/S02 packs stay hidden
     */
    private fun parseEpisodes(switchers: List<Switcher>): List<EpisodeEntry> {
        val singles = ArrayList<EpisodeEntry>()
        val seasonPacks = ArrayList<EpisodeEntry>()
        for (sw in switchers) {
            val label = sw.label?.trim().orEmpty()
            val vid = sw.videoId?.trim().orEmpty()
            if (vid.isBlank()) continue

            val sxxexx = Regex("""S(\d{1,2})\s?E(\d{1,4})""", RegexOption.IGNORE_CASE).find(label)
            val exx = Regex("""^E(\d{1,3})(?:\s?-\s?(\d{1,3}))?$""", RegexOption.IGNORE_CASE).find(label)
            val sxx = Regex("""^S(\d{1,2})\b""", RegexOption.IGNORE_CASE).find(label)
            when {
                sxxexx != null -> singles.add(
                    EpisodeEntry(sxxexx.groupValues[1].toInt(), sxxexx.groupValues[2].toInt(), null, vid)
                )

                exx != null -> {
                    val start = exx.groupValues[1].toInt()
                    val end = exx.groupValues[2].toIntOrNull()
                    val name = if (end != null && end > start) "E%02d-E%02d".format(start, end) else null
                    singles.add(EpisodeEntry(1, start, name, vid))
                }

                sxx != null -> seasonPacks.add(EpisodeEntry(sxx.groupValues[1].toInt(), 1, label, vid))
            }
        }
        val seasonsWithSingles = singles.mapTo(HashSet()) { it.season }
        return (singles + seasonPacks.filter { it.season !in seasonsWithSingles })
            .distinctBy { it.season to it.episode }
            .sortedWith(compareBy({ it.season }, { it.episode }))
    }

    // ---------------- Links ----------------

    /**
     * data = VideoRef json. Every quality of the video is its own video_id on the
     * server (type=app_switchers), so each quality resolves to its own direct file.
     * Without qualities the video_id itself is resolved once.
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val ref = runCatching { parseJson<VideoRef>(data) }.getOrNull() ?: return false
        val site = FibwatchApi.siteById(ref.site)

        val qualities = runCatching { FibwatchApi.switchers(site, ref.videoId) }.getOrNull()
            ?.qualities.orEmpty()
            .filter { !it.videoId.isNullOrBlank() && !it.label.isNullOrBlank() }
            .map { it.label!! to it.videoId!! }

        val variants: List<Pair<String?, String>> =
            if (qualities.isNotEmpty()) qualities else listOf(null to ref.videoId)

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        variants.amap { (label, videoId) ->
            runCatching {
                val video = FibwatchApi.video(site, videoId) ?: return@runCatching
                if (!video.gate.isNullOrBlank()) return@runCatching  // locked behind the watch page

                val file = video.url?.takeIf { it.isNotBlank() }
                    ?: video.downloadUrl?.takeIf { it.isNotBlank() }
                    ?: return@runCatching

                video.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                    runCatching { subtitleCallback(SubtitleFile("Subtitle", sub)) }
                }

                val qualityLabel = label ?: qualityFromTitle(video.title) ?: "Video"
                // brackets in the file name are percent-encoded; plain clients accept that
                val safeUrl = file.replace("[", "%5B").replace("]", "%5D")
                if (seenUrls.add(safeUrl)) {
                    callback(
                        newExtractorLink(
                            "Fibwatch", "Fibwatch · $qualityLabel", safeUrl, ExtractorLinkType.VIDEO,
                        ) {
                            this.quality = getQualityFromName(qualityLabel)
                            // the main fibwatch CDN (zertgb.b-cdn.net) needs this referer;
                            // every other CDN of the network accepts it too (live tested)
                            this.headers = mapOf(
                                "Referer" to FibwatchApi.PLAY_REFERER,
                                "User-Agent" to FibwatchApi.PLAYER_UA,
                            )
                        }
                    )
                }
            }
        }
        return true
    }

    /** trailing quality of a video title, e.g. "... WEB-DL 1080P" -> "1080P" */
    private fun qualityFromTitle(title: String?): String? {
        title ?: return null
        return Regex("""(2160p|1440p|1080p|720p|576p|480p|360p)\s*$""", RegexOption.IGNORE_CASE)
            .find(title)?.groupValues?.get(1)
    }
}
