package com.storytv

import android.content.Context
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.security.SecureRandom

class StoryTvProvider : MainAPI() {
    companion object {
        var context: Context? = null
        private const val PREFS_NAME = "StoryTv"
        private const val PREF_DEVICE_ID = "device_id"

        private const val HOME_PAGE_SIZE = 30
        private const val MAX_HOME_PAGES = 20
        private const val MAX_METADATA_CALLS = 200
    }

    override var mainUrl = "https://api.appsdone.online"
    override var name = "Story TV"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.TvSeries)

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val appVersion = "1.2.4"
    private val platform = "1" // 1 = Android
    private val osName = "Android 13 (API 33)"

    /** Per-install device id (16 hex chars). */
    private val deviceId: String by lazy {
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs?.getString(PREF_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            val fresh = bytes.joinToString("") { "%02x".format(it) }
            prefs?.edit()?.putString(PREF_DEVICE_ID, fresh)?.apply()
            fresh
        }
    }

    private fun apiHeaders(): Map<String, String> = mapOf(
        "User-Agent" to "okhttp/4.9.0",
        "appVersion" to appVersion,
        "platform" to platform,
        "deviceId" to deviceId,
        "os" to osName,
        "ts" to System.currentTimeMillis().toString(),
        "network_type" to "WIFI",
        "Accept" to "application/json"
    )

    private val playbackHeaders = mapOf("User-Agent" to "okhttp/4.9.0")

    private inline fun <reified T> parse(json: String): T? =
        try {
            mapper.readValue<T>(json)
        } catch (_: Exception) {
            null
        }

    // ===================== Home page =====================

    // Sections come from StorySections: tick, reorder and rename them in the
    // plugin settings ("Manage Sections").
    override val mainPage = mainPageOf(*StorySections.mainPage().toTypedArray())

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            // CloudStream starts at page 1, the API feed is 0-based
            val apiPage = (page - 1).coerceAtLeast(0)
            if (page > MAX_HOME_PAGES) return newHomePageResponse(emptyList(), false)

            // key = "group|sectionId"
            val sectionId = request.data.substringAfter("|")
            val url = "$mainUrl/feedservice/v1/shows/$sectionId?page=$apiPage&size=$HOME_PAGE_SIZE"
            val response = parse<ApiResponse<ShowsPageData>>(app.get(url, headers = apiHeaders()).text)
            val items = response?.data?.content.orEmpty().mapNotNull { it.toSearchResponse() }

            // An empty page means the section is finished
            newHomePageResponse(HomePageList(request.name, items), items.isNotEmpty() && page < MAX_HOME_PAGES)
        } catch (_: Exception) {
            newHomePageResponse(emptyList(), false)
        }
    }

    // ===================== Search =====================

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        return try {
            if (query.isBlank()) return newSearchResponseList(emptyList(), false)

            val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
            val url = "$mainUrl/searchservice/v1/search/$encoded?page=${(page - 1).coerceAtLeast(0)}"
            val response = parse<ApiResponse<SearchData>>(app.get(url, headers = apiHeaders()).text)
            val data = response?.data

            val items = data?.content.orEmpty().mapNotNull { it.toSearchResponse() }
            val hasNext = items.isNotEmpty() && data?.last != true
            newSearchResponseList(items, hasNext)
        } catch (_: Exception) {
            newSearchResponseList(emptyList(), false)
        }
    }

    // ===================== Details =====================

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val showId = url.substringAfterLast('/').trim()
            if (showId.isBlank()) return null

            val infoUrl = "$mainUrl/feedservice/v1/showInfo/$showId"
            val info = parse<ApiResponse<ShowInfoData>>(app.get(infoUrl, headers = apiHeaders()).text)?.data
                ?: return null

            val title = info.title ?: return null
            val metadata = info.metadata
            val poster = info.imageUrl

            val listUrl = "$mainUrl/feedservice/v1/episode/list/$showId"
            val listData = parse<ApiResponse<EpisodeListData>>(app.get(listUrl, headers = apiHeaders()).text)?.data
            val epCount = listData?.epCount
                ?: info.watchInfo?.totalEpisodes?.toIntOrNull()
                ?: info.numOfEpisodes
                ?: 0

            val episodes = fetchAllEpisodes(showId, epCount).mapNotNull { ep ->
                val index = ep.index ?: return@mapNotNull null
                val contentId = ep.contentId ?: return@mapNotNull null
                newEpisode(data = EpisodeData.of(showId, contentId, index, ep.epsUrl)) {
                    this.name = "Episode $index"
                    this.episode = index
                    this.posterUrl = ep.thumb
                    this.description = ep.subTxt
                }
            }

            val plot = buildString {
                metadata?.genre?.let { appendLine("Genre: $it") }
                metadata?.tags?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
                    ?.let { appendLine("Themes: ${it.joinToString(", ")}") }
                info.watchInfo?.totalEpisodes?.let { appendLine("Episodes: $it") }
                info.watchInfo?.vc?.let { appendLine("Views: $it") }
                if (episodes.isEmpty()) {
                    appendLine()
                    appendLine(
                        if (info.epUrl.isNullOrBlank()) "This drama is currently unavailable on the Story TV servers."
                        else "Only episode 1 of this drama is currently available on the Story TV servers."
                    )
                }
            }.trim().ifEmpty { null }

            // Keep episode 1 playable when the episode windows are empty
            val finalEpisodes = episodes.ifEmpty {
                info.epUrl?.takeIf { it.isNotBlank() }?.let { preview ->
                    listOf(
                        newEpisode(data = EpisodeData.of(showId, "1", 1, preview)) {
                            this.name = "Episode 1"
                            this.episode = 1
                            this.posterUrl = poster
                            this.description = "Preview - the remaining episodes are not available yet."
                        }
                    )
                }.orEmpty()
            }

            newTvSeriesLoadResponse(name = title, url = showId, type = TvType.TvSeries, episodes = finalEpisodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Walks the episode metadata windows until the whole show is covered:
     * cursor=N&dir=next returns roughly episodes [N-1 .. N+3].
     */
    private suspend fun fetchAllEpisodes(showId: String, epCount: Int): List<EpisodeContent> {
        val byIndex = mutableMapOf<Int, EpisodeContent>()
        var cursor = 1
        var guard = 0
        while (guard++ < MAX_METADATA_CALLS) {
            val window = fetchEpisodeWindow(showId, cursor, "next") ?: break
            val fresh = window.mapNotNull { ep ->
                ep.index?.takeIf { it > 0 }?.let { it to ep }
            }
            if (fresh.isEmpty()) break

            val newOnes = fresh.filter { it.first !in byIndex.keys }
            fresh.forEach { byIndex[it.first] = it.second }

            val last = fresh.maxOf { it.first }
            if (epCount > 0 && last >= epCount) break
            if (newOnes.isEmpty()) break

            cursor = last + 1
        }
        return byIndex.values.sortedBy { it.index }
    }

    private suspend fun fetchEpisodeWindow(
        showId: String,
        cursor: Int,
        dir: String,
    ): List<EpisodeContent>? {
        return try {
            val url = "$mainUrl/feedservice/v1/episode/metadata/$showId?cursor=$cursor&dir=$dir"
            val response = parse<ApiResponse<EpisodeWindowData>>(app.get(url, headers = apiHeaders()).text)
            response?.data?.content ?: emptyList()
        } catch (_: Exception) {
            null
        }
    }

    // ===================== Links =====================

    /**
     * data = "showId|contentId|episodeIndex|epsUrl" from load(). The embedded
     * URL is played directly; only a missing or dead URL triggers a refresh.
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return try {
            val parts = data.split("|")
            val showId = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return false
            val contentId = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
            val index = parts.getOrNull(2)?.toIntOrNull() ?: 1
            val embeddedUrl = parts.getOrNull(3)?.takeIf { it.startsWith("http") }

            var masterUrl: String? = embeddedUrl
            var masterText = if (masterUrl != null) fetchMasterText(masterUrl) else null

            if (masterText == null || !StoryTvHls.looksLikePlaylist(masterText)) {
                val fresh = refreshEpisodeUrl(showId, contentId, index)
                if (fresh != null && fresh != masterUrl) {
                    masterUrl = fresh
                    masterText = fetchMasterText(fresh)
                }
            }

            val url = masterUrl?.takeIf { it.isNotBlank() } ?: return false
            val quality = if (masterText != null && StoryTvHls.looksLikePlaylist(masterText)) {
                StoryTvHls.topResolution(masterText) ?: Qualities.Unknown.value
            } else {
                Qualities.Unknown.value
            }

            callback.invoke(
                newExtractorLink(source = name, name = name, url = url, type = ExtractorLinkType.M3U8) {
                    this.headers = playbackHeaders
                    this.quality = quality
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun refreshEpisodeUrl(showId: String, contentId: String?, index: Int): String? {
        if (contentId != null) {
            fetchEpisodeWindow(showId, index, "next")?.firstOrNull { it.contentId == contentId }?.epsUrl
                ?.let { return it }
            fetchEpisodeWindow(showId, index, "prev")?.firstOrNull { it.contentId == contentId }?.epsUrl
                ?.let { return it }
        }
        return try {
            val infoUrl = "$mainUrl/feedservice/v1/showInfo/$showId"
            parse<ApiResponse<ShowInfoData>>(app.get(infoUrl, headers = apiHeaders()).text)?.data?.epUrl
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchMasterText(url: String): String? =
        try {
            app.get(url, headers = playbackHeaders).text
        } catch (_: Exception) {
            null
        }

    // ===================== Episode data format =====================

    /** "showId|contentId|episodeIndex|epsUrl" (the URL has no '|', so a plain split is safe). */
    private object EpisodeData {
        fun of(showId: String, contentId: String, index: Int, url: String?): String =
            "$showId|$contentId|$index|${url ?: ""}"
    }

    private fun ShowDto.toSearchResponse(): SearchResponse? {
        val showTitle = title?.takeIf { it.isNotBlank() } ?: return null
        val id = id?.takeIf { it.isNotBlank() } ?: return null
        return newMovieSearchResponse(name = showTitle, url = id, type = TvType.TvSeries) {
            this.posterUrl = imageUrl
        }
    }
}
