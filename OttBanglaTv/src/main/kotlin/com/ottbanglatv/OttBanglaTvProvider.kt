package com.ottbanglatv

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import java.net.URLEncoder

/**
 * OttBanglaTv: only the live TV channels of OttBangla.
 *
 * Two home categories, exactly like the app's menu:
 *  - "Live Tv"   - the site's channels grouped by its own categories
 *    (Movie Channel, BD Channel-(বাংলা চ্যানেল), News Channel, ...). The
 *    category list is fetched from the API on every home load, so a category
 *    the site adds or removes shows up by itself; each row is named exactly
 *    as the API's "title", nothing prefixed or hardcoded.
 *  - "Live Tv 2" - the flat all_tv_channel list (every channel in one grid).
 *
 * Search searches TV channels only (search type=live), never movies or
 * series. No TMDB here: a channel shows the site's own poster and banner.
 *
 * Streams are HLS. The link carries the official app's User-Agent - the app
 * builds "Dalvik/2.1.0/<appVersion> (Linux;Android <os>) ExoPlayerLib/2.18.7"
 * (decompiled PlayerActivity.S), and the khelalive.top CDNs redirect every
 * other UA to Telegram. Channel fields user_agent / referer / origin /
 * cookie from the API override the default, like ChannelData.toStreamData().
 */
class OttBanglaTvProvider : MainAPI() {
    override var mainUrl = "https://ottbangla.top"
    override var name = "OttBanglaTv"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Live)

    private val api = "$mainUrl/rest-api/v130/"
    private val apiKey = "ott5\$%\$ff-*)( piry ."

    private val headers = mapOf(
        "API-KEY" to apiKey,
        "User-Agent" to "okhttp/4.9.0",
        "Accept" to "application/json",
    )

    /** The official app's ExoPlayer User-Agent (versionName 2.1.0). */
    private val appUserAgent = "Dalvik/2.1.0/2.1.0 (Linux;Android 13) ExoPlayerLib/2.18.7"

    // ---------------- API ----------------

    private suspend fun get(path: String): JsonNode? = runCatching {
        val res = app.get(api + path, headers = headers)
        if (res.code != 200) return@runCatching null
        mapper.readTree(res.text)
    }.getOrNull()

    /** The site's live TV categories, live from the API on every call. */
    private suspend fun categories(): List<JsonNode> =
        get("all_tv_channel_by_category?limit=100")?.toList().orEmpty()

    // ---------------- URL helpers ----------------

    /**
     * Card URLs are absolute "$mainUrl/tv/<id>"-style links so the app never
     * rewrites them, and [load]/[loadLinks] parse the id from the end.
     */
    private fun channelUrl(id: String): String = "$mainUrl/tv/$id"

    private fun parseChannelUrl(url: String): String? {
        val parts = url.substringAfter("://", url).split("/")
        val index = parts.indexOfFirst { it == "tv" }
        return parts.getOrNull(index + 1)?.takeIf { it.isNotBlank() }
    }

    // ---------------- Home ----------------

    override val mainPage = mainPageOf(
        "categories" to "Live Tv",
        "all" to "Live Tv 2",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // "Live Tv 2": every channel in one flat grid (the endpoint returns the
        // same fixed list for every page, so only the first page has content).
        if (request.data == "all") {
            val channels = get("all_tv_channel?page=$page")?.toList().orEmpty()
            val items = channels.mapNotNull { it.toSearch() }
            return newHomePageResponse(HomePageList(request.name, items), false)
        }

        // "Live Tv": one row per site category, named exactly as the API's
        // "title" ("Movie Channel", "BD Channel-(বাংলা চ্যানেল)", ...). The
        // category list is fetched from the API on every home load, so a
        // category the site adds or removes shows up by itself; nothing is
        // hardcoded. Fixed lists -> only the first page has content.
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val rows = categories().mapNotNull { cat ->
            val title = cat["title"]?.asText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val items = cat["channels"]?.toList().orEmpty().mapNotNull { it.toSearch() }
            HomePageList(title, items)
        }
        return newHomePageResponse(
            rows.ifEmpty { listOf(HomePageList(request.name, emptyList())) }, false
        )
    }

    // ---------------- Search ----------------

    /** TV channels only, never movies or series (search type=live). */
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = get("search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page&type=live")
        val items = data?.get("tv_channels")?.toList().orEmpty()
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        return newSearchResponseList(items, false)
    }

    /** Channel card: the API "thumbnail_url" is the square logo, "poster_url" the wide banner. */
    private fun JsonNode.toSearch(): SearchResponse? {
        val id = this["live_tv_id"]?.asText() ?: return null
        val name = this["tv_name"]?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return newLiveSearchResponse(name, channelUrl(id), TvType.Live) {
            this.posterUrl = this@toSearch["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val id = parseChannelUrl(url) ?: throw ErrorLoadingException("No channel id in url")
        val data = get("single_details?type=tv&id=$id")
            ?: throw ErrorLoadingException("No data from the API")
        val name = data["tv_name"]?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ErrorLoadingException("No channel name")
        val poster = data["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        val background = data["poster_url"]?.asText()?.takeIf { it.isNotBlank() } ?: poster
        val plot = data["description"]?.asText()?.takeIf { it.isNotBlank() }
        val label = data["stream_label"]?.asText()?.takeIf { it.isNotBlank() }

        return newLiveStreamLoadResponse(name, channelUrl(id), channelUrl(id)) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = plot ?: label?.let { "$name - $it" } ?: name
            this.tags = label?.let { listOf(it) }
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = parseChannelUrl(data) ?: return false
        val details = get("single_details?type=tv&id=$id") ?: return false
        var found = false

        // The official app's UA by default; per-channel API values override it,
        // exactly like ChannelData.toStreamData() in the app.
        fun headersOf(node: JsonNode): Map<String, String> {
            val ua = node["user_agent"]?.asText()?.takeIf { it.isNotBlank() && it != "Default" }
                ?: appUserAgent
            val extra = buildMap {
                node["referer"]?.asText()?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
                node["origin"]?.asText()?.takeIf { it.isNotBlank() }?.let { put("Origin", it) }
                node["cookie"]?.asText()?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            }
            return mapOf("User-Agent" to ua) + extra
        }

        suspend fun send(url: String?, label: String, fileType: String?, headerNode: JsonNode) {
            if (!url.isNullOrEmpty() && url.startsWith("http")) {
                found = true
                callback.invoke(
                    newExtractorLink(name, label.ifBlank { name }, url, linkType(url, fileType)) {
                        this.quality = Qualities.Unknown.value
                        this.headers = headersOf(headerNode)
                    }
                )
            }
        }

        // The main stream, then any additional media sources of the channel
        // (their "source" is the stream type, "url" the playable link).
        send(details["stream_url"]?.asText(), details["stream_label"]?.asText() ?: name,
            details["stream_from"]?.asText(), details)
        details["additional_media_source"]?.forEach { media ->
            val label = media["label"]?.asText()?.takeIf { it.isNotBlank() }
                ?: details["tv_name"]?.asText() ?: name
            send(media["url"]?.asText(), label, media["source"]?.asText(), media)
        }
        return found
    }

    private fun linkType(url: String, fileType: String?): ExtractorLinkType = when {
        url.contains(".m3u8", true) || fileType.equals("hls", true) -> ExtractorLinkType.M3U8
        url.contains(".mpd", true) || fileType.equals("dash", true) -> ExtractorLinkType.DASH
        else -> ExtractorLinkType.VIDEO
    }

    /**
     * The CDNs answer direct files with an unquoted Content-Disposition filename,
     * which makes Cronet abort with ERR_RESPONSE_HEADERS_MULTIPLE_CONTENT_DISPOSITION;
     * the header is dropped for progressive video links, same workaround as the
     * other providers in this repo.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        if (extractorLink.type != ExtractorLinkType.VIDEO) return null
        return Interceptor { chain ->
            chain.proceed(chain.request()).newBuilder().removeHeader("Content-Disposition").build()
        }
    }

    companion object {
        private val mapper by lazy { com.fasterxml.jackson.module.kotlin.jacksonObjectMapper() }
    }
}
