package com.vzy

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*

/**
 * Vzy provider for CloudStream.
 *
 * Backed by the Kaltura OTT catalog of the Vzy aggregator (partner 5093).
 * Home sections are catalog queries with real server-side pagination.
 * Search uses the Sara search service, which returns a single grouped
 * result page (up to 50 titles) with no server-side paging; results are
 * enriched with one batch catalog call for artwork.
 * Series episodes are loaded page by page from the catalog (50 per page).
 * Titles carried through a partner deeplink (JioHotstar and similar) have
 * no hosted stream in the catalog and will play empty.
 */
class VzyProvider : MainAPI() {
    override var mainUrl = "https://www.vzy.one"
    override var name = "Vzy"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // ---------------- Constants ----------------

    private val ottBase = "https://5093.dsp1.ott.kaltura.com/api_v3/service"
    private val searchUrl = "https://sara-search.dish.watcho.com/v1/getESearchResults"
    private val PARTNER_ID = "5093"
    private val API_VERSION = "11.0.2.1"
    private val CLIENT_TAG = "VzyCs3-v1"
    private val TENANT_ID = "f180ee7e-5309-4901-a89f-7002e4f66b33"
    private val PROJECT_ID = "ffc3178dccc24e05a5dee82b278c8c2a"
    private val HOME_PAGE_SIZE = 20
    private val EPISODE_PAGE_SIZE = 50
    private val SEARCH_PAGE_SIZE = 50
    private val MAX_EPISODE_PAGES = 12

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Accept" to "application/json",
    )

    /** Media type ids in the catalog: 679 movie, 681 series, 688 episode. */
    private val TYPE_MOVIE = 679
    private val TYPE_SERIES = 681

    @Volatile
    private var cachedKs: String? = null

    // ---------------- Main page ----------------

    override val mainPage = mainPageOf(
        "latest" to "Latest on Vzy",
        "bengali" to "Bengali Movies & Series",
        "hindi" to "Hindi Movies & Series",
        "devotional" to "Devotional & Spiritual",
        "free" to "Free to Watch",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (ksql, orderBy) = sectionQuery(request.data)
        val items = assetList(ksql, orderBy, page, HOME_PAGE_SIZE)
            ?.get("objects")?.toList()
            ?.mapNotNull { it.toSearch() }
            ?: emptyList()
        return newHomePageResponse(HomePageList(request.name, items), items.size >= HOME_PAGE_SIZE)
    }

    private fun sectionQuery(section: String): Pair<String, String?> = when (section) {
        "latest" -> "asset_type = '681'" to "START_DATE_DESC"
        "bengali" -> "(and asset_type = '681' VideoLanguage = 'Bengali')" to null
        "hindi" -> "(and asset_type = '681' VideoLanguage = 'Hindi')" to null
        "devotional" -> "(and asset_type = '681' Genre ~ 'Devotional')" to null
        "free" -> "(and asset_type = '681' DRMType = 'Free')" to null
        else -> "asset_type = '681'" to "START_DATE_DESC"
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (page > 1) return newSearchResponseList(emptyList(), false)

        val params = mapOf(
            "searchQuery" to query,
            "page" to "1",
            "parental_ratings" to "U,U/A 7+,U/A 13+,U/A 16+,A",
            "geoLanguageCode" to "",
            "languagePreferences" to "",
            "t_id" to TENANT_ID,
            "p_id" to PROJECT_ID,
            "user_subscription_pack" to "",
            "ispCp" to "",
            "size" to "$SEARCH_PAGE_SIZE",
            "platform" to "WEB_DES",
        )
        val res = app.get(searchUrl, params = params, headers = headers)
        if (res.code != 200) return newSearchResponseList(emptyList(), false)
        val root = mapper.readTree(res.text).get("data")
        val hits = root?.get("result")?.toList()
            ?.filter { it["asset_type"]?.asText() in setOf("series", "movie") }
            ?: return newSearchResponseList(emptyList(), false)

        // One batch call fetches artwork and full type info for all hits.
        val ids = hits.mapNotNull { it["id"]?.asText() }
        val catalog = catalogByIds(ids).associateBy { it["id"]?.asText() }

        val items = hits.mapNotNull { hit ->
            catalog[hit["id"]?.asText()]?.toSearch()
        }.distinctBy { it.url }
        return newSearchResponseList(items, false)
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val (_, id) = parseItemUrl(url)
        if (id.isBlank()) throw ErrorLoadingException("No id in url")
        val asset = assetList("media_id:'$id'", null, 1, 1)
            ?.get("objects")?.firstOrNull()
            ?: throw ErrorLoadingException("No data from the API")

        val title = asset["name"]?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ErrorLoadingException("No title")
        val series = asset.isSeries()
        val poster = asset.artwork("2x3", "2x3", 480, 720)
        val background = asset.artwork("16x9", "16x9_Cover", 1280, 720)
        val plot = asset.meta("LongSummary")
            ?: asset.meta("ShortSummary")
            ?: asset["description"]?.asText()?.takeIf { it.isNotBlank() }
        val year = asset.meta("Year")?.toIntOrNull()
            ?: asset.meta("ReleaseDate")?.take(4)?.toIntOrNull()?.takeIf { it > 1900 }
        val duration = asset.meta("RunTime")?.minutes()
        val recommendations = related(id)

        if (series) {
            val seriesId = asset.meta("SeriesID")
                ?: asset["externalId"]?.asText()?.takeIf { it.isNotBlank() }
                ?: throw ErrorLoadingException("No series id")
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodesOf(seriesId)) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = plot
            this.year = year
            this.duration = duration
            this.recommendations = recommendations
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = parseItemUrl(data).second.toIntOrNull() ?: return false
        val body = mapOf(
            "id" to id,
            "assetReferenceType" to "media",
            "playbackContext" to mapOf(
                "objectType" to "KalturaAssetPlaybackContextOptions",
                "context" to "START_SESSION",
            ),
        )
        val node = ottPost("asset/action/get", body) ?: return false
        var found = false

        node["mediaFiles"]?.toList()?.forEach { file ->
            val link = file["url"]?.asText()?.takeIf { it.startsWith("http") } ?: return@forEach
            // DASH_WV is Widevine-encrypted and cannot be played here.
            when (file["type"]?.asText()) {
                "HLS_FP" -> {
                    callback(newExtractorLink(name, name, link, ExtractorLinkType.M3U8))
                    found = true
                }
                "DASH" -> {
                    callback(newExtractorLink(name, name, link, ExtractorLinkType.DASH))
                    found = true
                }
            }
        }
        return found
    }

    // ---------------- Catalog access ----------------

    private suspend fun assetList(
        ksql: String,
        orderBy: String?,
        page: Int,
        pageSize: Int,
    ): JsonNode? {
        val filter = linkedMapOf<String, Any?>(
            "objectType" to "KalturaSearchAssetListFilter",
            "kSql" to ksql,
        )
        orderBy?.let { filter["orderBy"] = it }
        return ottPost(
            "asset/action/list",
            mapOf(
                "filter" to filter,
                "pager" to mapOf("pageIndex" to page, "pageSize" to pageSize),
                "language" to "en",
            )
        )
    }

    private suspend fun catalogByIds(ids: List<String>): List<JsonNode> {
        if (ids.isEmpty()) return emptyList()
        return assetList("media_id:'${ids.joinToString(",")}'", null, 1, SEARCH_PAGE_SIZE)
            ?.get("objects")?.toList() ?: emptyList()
    }

    private suspend fun related(id: String): List<SearchResponse> {
        val assetId = id.toIntOrNull() ?: return emptyList()
        return ottPost(
            "asset/action/list",
            mapOf(
                "filter" to mapOf(
                    "objectType" to "KalturaRelatedFilter",
                    "idEqual" to assetId,
                    "typeIn" to "679,681",
                    "excludeWatched" to false,
                    "orderBy" to "START_DATE_DESC",
                ),
                "pager" to mapOf("pageIndex" to 1, "pageSize" to 20),
                "language" to "en",
            )
        )?.get("objects")?.toList()?.mapNotNull { it.toSearch() } ?: emptyList()
    }

    private suspend fun episodesOf(seriesId: String): List<Episode> {
        val episodes = mutableListOf<Episode>()
        var page = 1
        while (page <= MAX_EPISODE_PAGES) {
            val result = assetList("SeriesID = '$seriesId'", null, page, EPISODE_PAGE_SIZE)
            val objects = result?.get("objects")?.toList()
            if (objects.isNullOrEmpty()) break
            episodes += objects.mapNotNull { it.toEpisode() }
            val total = result["totalCount"]?.asInt() ?: episodes.size
            if (episodes.size >= total) break
            page++
        }
        return episodes.sortedWith(
            compareBy({ it.season ?: 0 }, { it.episode ?: 0 })
        )
    }

    /** Anonymous Kaltura session, refreshed once when the backend rejects it. */
    private suspend fun ottPost(path: String, body: Map<String, Any?>): JsonNode? = runCatching {
        suspend fun call(): JsonNode {
            val payload = LinkedHashMap<String, Any?>(body).apply {
                put("apiVersion", API_VERSION)
                put("ks", ks())
                put("ClientTag", CLIENT_TAG)
            }
            val res = app.post("$ottBase/$path", json = payload, headers = headers)
            val root = mapper.readTree(res.text)
            return root.get("result") ?: root
        }
        var node = call()
        if (node.has("error") && node["error"]?.get("message")?.asText()?.contains("session", true) == true) {
            cachedKs = null
            node = call()
        }
        node.takeUnless { it.has("error") || it.isNull }
    }.getOrNull()

    private suspend fun ks(): String {
        cachedKs?.let { return it }
        val res = app.post(
            "$ottBase/ottuser/action/anonymouslogin",
            json = mapOf(
                "ClientTag" to CLIENT_TAG,
                "apiVersion" to API_VERSION,
                "partnerId" to PARTNER_ID,
            ),
            headers = headers,
        )
        val token = mapper.readTree(res.text).path("result").path("ks").asText().takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Anonymous session failed")
        cachedKs = token
        return token
    }

    // ---------------- Mapping ----------------

    private fun JsonNode.toSearch(): SearchResponse? {
        val id = this["id"]?.asText() ?: return null
        val title = this["name"]?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val series = isSeries()
        val poster = artwork("2x3", "2x3", 480, 720)
        val year = meta("Year")?.toIntOrNull()
            ?: meta("ReleaseDate")?.take(4)?.toIntOrNull()?.takeIf { it > 1900 }
        return if (series) {
            newTvSeriesSearchResponse(title, itemUrl(series, id), TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, itemUrl(series, id), TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun JsonNode.toEpisode(): Episode? {
        val id = this["id"]?.asText() ?: return null
        val season = meta("SeasonNumber")?.toIntOrNull() ?: 1
        val episode = meta("EpisodeNumber")?.toIntOrNull()
        val episodeName = meta("EpisodeName")?.takeIf { it.isNotBlank() }
        val assetName = this["name"]?.asText()?.trim()
        return newEpisode(itemUrl(true, id)) {
            this.name = episodeName ?: assetName ?: "Episode $episode"
            this.season = season
            this.episode = episode
            this.posterUrl = artwork("16x9", "16x9", 320, 180)
        }
    }

    private fun JsonNode.isSeries(): Boolean {
        if (this["type"]?.asInt() == TYPE_MOVIE) return false
        if (this["type"]?.asInt() == TYPE_SERIES) return true
        return !meta("SeriesID").isNullOrBlank()
    }

    private fun JsonNode.meta(name: String): String? =
        this["metas"]?.get(name)?.get("value")?.asText()
            ?.takeIf { it.isNotBlank() && it != "null" }

    private fun JsonNode.artwork(ratio: String, typeName: String, width: Int, height: Int): String? {
        val images = this["images"]?.toList() ?: return null
        val preferred = images.firstOrNull { it["imageTypeName"]?.asText() == typeName }
            ?: images.firstOrNull { it["ratio"]?.asText() == ratio }
            ?: images.firstOrNull()
        val url = preferred?.get("url")?.asText()?.takeIf { it.startsWith("http") } ?: return null
        return "$url/width/$width/height/$height"
    }

    /** "00:43:53" style runtime converted to minutes. */
    private fun String.minutes(): Int? {
        val parts = split(":").map { it.trim().toIntOrNull() ?: 0 }
        if (parts.size == 3) return parts[0] * 60 + parts[1]
        if (parts.size == 2) return parts[0]
        return null
    }

    private fun itemUrl(series: Boolean, id: String): String =
        "$mainUrl/asset/${if (series) "series" else "movie"}/$id"

    /** "$mainUrl/asset/series/8247240" -> ("series", "8247240"). */
    private fun parseItemUrl(url: String): Pair<String, String> {
        val parts = url.substringAfter("/asset/", "").split("/")
        if (parts.size < 2) return "" to ""
        return parts[0] to parts[1]
    }

    companion object {
        private val mapper by lazy { com.fasterxml.jackson.module.kotlin.jacksonObjectMapper() }
    }
}
