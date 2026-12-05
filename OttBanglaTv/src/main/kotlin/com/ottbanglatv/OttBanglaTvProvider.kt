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
 * Two home categories, exactly as the site groups them:
 *  - "Live Tv"  - the flat all_tv_channel list (125 channels, one page).
 *  - "Live Tv 2" - the same channels grouped by the site's own 12 categories
 *    (Sports, Hindi Channel, Kolkata, Kids, Event, Popular, Others, Music,
 *    Islamic, News, BD Channel, Movie Channel), one home row per category.
 *
 * Search searches TV channels only (search type=live), never movies or
 * series. No TMDB here: a channel entry shows the site's own poster,
 * background and label. Streams are HLS; the link carries the official
 * app's "exoplayer" User-Agent because the site's CDNs redirect every
 * other UA to Telegram.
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

    /** Category names come from the API; "cat/<id>" is only a stable section key. */
    private val categorySections = listOf(
        "1" to "Sports",
        "2" to "Hindi Channel",
        "3" to "Kolkata",
        "4" to "Kids",
        "5" to "Event",
        "6" to "Popular",
        "7" to "Others",
        "8" to "Music",
        "9" to "Islamic",
        "10" to "News",
        "11" to "BD Channel",
        "12" to "Movie Channel",
    )

    override val mainPage = mainPageOf(
        "all" to "Live Tv",
        *categorySections.map { (id, label) -> "cat/$id" to "Live Tv 2 · $label" }.toTypedArray(),
    )

    // ---------------- API ----------------

    private suspend fun get(path: String): JsonNode? = runCatching {
        val res = app.get(api + path, headers = headers)
        if (res.code != 200) return@runCatching null
        mapper.readTree(res.text)
    }.getOrNull()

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

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // "Live Tv": one flat list, everything the site has (the endpoint
        // returns the same 125 channels for every page, so page 2 is the end).
        if (request.data == "all") {
            val channels = get("all_tv_channel?page=$page")?.toList().orEmpty()
            val items = channels.mapNotNull { it.toSearch() }
            return newHomePageResponse(HomePageList(request.name, items), items.isNotEmpty() && page < 2)
        }

        // "Live Tv 2" rows: the site's own categories; same fixed list per
        // category, so only the first page has content.
        val categoryId = request.data.removePrefix("cat/")
        val groups = get("all_tv_channel_by_category?limit=100")?.toList().orEmpty()
        val channels = groups.firstOrNull { it["live_tv_category_id"]?.asText() == categoryId }
            ?.get("channels")?.toList().orEmpty()
        val items = channels.mapNotNull { it.toSearch() }
        return newHomePageResponse(HomePageList(request.name, items), false)
    }

    // ---------------- Search ----------------

    /** TV channels only, never movies or series (search type=live). */
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = get("search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page&type=live")
        val items = data?.get("tv_channels")?.toList().orEmpty()
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        return newSearchResponseList(items, items.isNotEmpty() && page < 5)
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

        // The stream url is the data url; loadLinks re-reads the channel so the
        // app can also refresh it from a recommendation card.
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

        suspend fun send(url: String?, label: String, fileType: String?) {
            if (!url.isNullOrEmpty() && url.startsWith("http")) {
                found = true
                callback.invoke(
                    newExtractorLink(name, label.ifBlank { name }, url, linkType(url, fileType)) {
                        this.quality = Qualities.Unknown.value
                        // The official app's ExoPlayer factory sends exactly this
                        // User-Agent and the site's CDNs block every other UA
                        // with a redirect to Telegram.
                        this.headers = mapOf("User-Agent" to "exoplayer")
                    }
                )
            }
        }

        // The main stream, then any additional media sources of the channel
        // (their "source" is the stream type, "url" the playable link).
        send(details["stream_url"]?.asText(), details["stream_label"]?.asText() ?: name,
            details["stream_from"]?.asText())
        details["additional_media_source"]?.forEach { media ->
            val label = media["label"]?.asText()?.takeIf { it.isNotBlank() }
                ?: details["tv_name"]?.asText() ?: name
            send(media["url"]?.asText(), label, media["source"]?.asText())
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
