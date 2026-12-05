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
 *    as the API's "title", nothing prefixed or hardcoded. The rows only show
 *    the first few cards in the home preview; open a row ("view all") to see
 *    every channel of the category.
 *  - "Live Tv 2" - the auto-update M3U playlists from home_content_for_android
 *    (SonyLiv, Tapmad, Toffee OTT...). This is its own channel list, separate
 *    from the API's live tv channels - it contains channels like Somoy TV,
 *    Zee Bangla, Nedbank Golf, FC Goa... that do not exist in all_tv_channel.
 *    Playlists are re-downloaded on every home load and parsed into one row
 *    per playlist (and per m3u group-title inside big playlists).
 *
 * Search searches TV channels only (search type=live), never movies or
 * series. No TMDB here: a channel shows the site's own poster and banner.
 *
 * Live edge: live cards get a fresh "t=" parameter in their dataUrl on every
 * [load]. CloudStream keys the resume (watch) position on the episode id, so
 * a stable url would replay the position saved minutes ago - a "past scene" -
 * instead of joining the current live edge. A unique dataUrl per open makes
 * the episode new every time, so playback always starts at the live edge.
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

    /** The auto-update M3U playlists of home_content_for_android (Live Tv 2). */
    private suspend fun playlists(): List<JsonNode> =
        get("home_content_for_android")?.get("playlists")?.toList().orEmpty()

    // ---------------- URL helpers ----------------

    /**
     * Card URLs are absolute "$mainUrl/..."-style links so the app never
     * rewrites them; [load]/[loadLinks] parse the provider-specific part.
     *
     * "api" channels are the site's own live tv (id -> single_details API);
     * "m3u" channels come from a Live Tv 2 playlist (index -> cached stream
     * entry of that playlist, no API details call needed).
     */
    private fun apiUrl(id: String) = "$mainUrl/tv/$id"
    private fun m3uUrl(playlistId: String, index: Int) = "$mainUrl/m3u/$playlistId/$index"

    private fun parseApiId(url: String): String? {
        val parts = url.substringAfter("://", url).split("/")
        val i = parts.indexOfFirst { it == "tv" }
        return parts.getOrNull(i + 1)?.takeIf { it.isNotBlank() }
    }

    private fun parseM3uRef(url: String): Pair<String, Int>? {
        val parts = url.substringAfter("://", url).split("/")
        val i = parts.indexOfFirst { it == "m3u" }
        val playlistId = parts.getOrNull(i + 1) ?: return null
        val index = parts.getOrNull(i + 2)?.toIntOrNull() ?: return null
        return playlistId to index
    }

    // ---------------- Home ----------------

    override val mainPage = mainPageOf(
        "categories" to "Live Tv",
        "playlists" to "Live Tv 2",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // "Live Tv 2": the auto-update playlists re-downloaded on every home
        // load. One row per playlist; a big playlist is split into its own
        // group-title rows so the channels stay grouped like in the m3u.
        if (request.data == "playlists") {
            if (page > 1) return newHomePageResponse(emptyList(), false)
            val rows = playlists().flatMap { pl -> pl.toRows() }
            return newHomePageResponse(
                rows.ifEmpty { listOf(HomePageList(request.name, emptyList())) }, false
            )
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
            val items = cat["channels"]?.toList().orEmpty().mapNotNull { it.toApiSearch() }
            HomePageList(title, items)
        }
        return newHomePageResponse(
            rows.ifEmpty { listOf(HomePageList(request.name, emptyList())) }, false
        )
    }

    // ---------------- M3U playlists (Live Tv 2) ----------------

    /** A parsed #EXTINF entry of an m3u playlist. */
    private data class M3uEntry(
        val name: String,
        val url: String,
        val logo: String?,
        val group: String?,
    )

    /**
     * A playlist node -> home rows. The m3u is downloaded and parsed each
     * time the home loads, so playlist-side updates (new matches, changed
     * tokens) show up by themselves. Entries are grouped by the m3u's own
     * group-title when there are several groups, otherwise one flat row.
     */
    private suspend fun JsonNode.toRows(): List<HomePageList> {
        val title = this["title"]?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val link = this["link"]?.asText()?.takeIf { it.startsWith("http") } ?: return emptyList()
        val playlistId = this["playlist_id"]?.asText() ?: title

        val entries = fetchM3u(link) ?: return listOf(HomePageList(title, emptyList()))
        val items = entries.mapIndexedNotNull { index, entry ->
            newLiveSearchResponse(entry.name, m3uUrl(playlistId, index), TvType.Live) {
                this.posterUrl = entry.logo
            }
        }
        val groups = entries.mapNotNull { it.group }.distinct()
        return if (groups.size > 1) {
            groups.map { group ->
                val groupItems = entries.asSequence()
                    .mapIndexedNotNull { index, entry ->
                        if (entry.group != group) return@mapIndexedNotNull null
                        newLiveSearchResponse(entry.name, m3uUrl(playlistId, index), TvType.Live) {
                            this.posterUrl = entry.logo
                        }
                    }.toList()
                HomePageList("$title - $group", groupItems)
            }
        } else {
            listOf(HomePageList(title, items))
        }
    }

    /** Download and parse an m3u playlist: #EXTINF lines followed by their url. */
    private suspend fun fetchM3u(url: String): List<M3uEntry>? = runCatching {
        val res = app.get(url, headers = mapOf("User-Agent" to "okhttp/4.9.0"))
        if (res.code != 200) return@runCatching null
        val entries = mutableListOf<M3uEntry>()
        var pending: M3uEntry? = null
        for (rawLine in res.text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXTINF") -> {
                    val name = line.substringAfterLast(",").trim()
                    val logo = Regex("tvg-logo=\"([^\"]*)\"").find(line)?.groupValues?.get(1)
                        ?.takeIf { it.isNotBlank() }
                    val group = Regex("group-title=\"([^\"]*)\"").find(line)?.groupValues?.get(1)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                    pending = M3uEntry(name, "", logo, group)
                }
                line.startsWith("http") -> {
                    pending?.let { entries.add(it.copy(url = line)) }
                    pending = null
                }
            }
        }
        entries
    }.getOrNull()

    // ---------------- Search ----------------

    /** TV channels only, never movies or series (search type=live). */
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = get("search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page&type=live")
        val items = data?.get("tv_channels")?.toList().orEmpty()
            .mapNotNull { it.toApiSearch() }
            .distinctBy { it.url }
        return newSearchResponseList(items, false)
    }

    /** API channel card: "thumbnail_url" is the square logo. */
    private fun JsonNode.toApiSearch(): SearchResponse? {
        val id = this["live_tv_id"]?.asText() ?: return null
        val name = this["tv_name"]?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return newLiveSearchResponse(name, apiUrl(id), TvType.Live) {
            this.posterUrl = this@toApiSearch["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        // Live Tv 2 playlist channel: details straight from the cached m3u.
        parseM3uRef(url)?.let { (playlistId, index) ->
            val pl = playlists().firstOrNull {
                it["playlist_id"]?.asText() == playlistId || it["title"]?.asText() == playlistId
            } ?: throw ErrorLoadingException("Playlist not found")
            val link = pl["link"]?.asText()?.takeIf { it.startsWith("http") }
                ?: throw ErrorLoadingException("Playlist has no link")
            val entry = fetchM3u(link)?.getOrNull(index)
                ?: throw ErrorLoadingException("Channel not found in playlist")
            // Fresh "t" every load: the episode is new for CloudStream every
            // time, so no old watch position is applied (always live edge).
            val dataUrl = "$url?t=${System.currentTimeMillis()}"
            return newLiveStreamLoadResponse(entry.name, dataUrl, dataUrl) {
                this.posterUrl = entry.logo
                this.plot = pl["title"]?.asText()?.let { "$it - ${entry.name}" } ?: entry.name
            }
        }

        // API live tv channel (Live Tv section / search).
        val id = parseApiId(url) ?: throw ErrorLoadingException("No channel id in url")
        val data = get("single_details?type=tv&id=$id")
            ?: throw ErrorLoadingException("No data from the API")
        val name = data["tv_name"]?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ErrorLoadingException("No channel name")
        val poster = data["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        val background = data["poster_url"]?.asText()?.takeIf { it.isNotBlank() } ?: poster
        val plot = data["description"]?.asText()?.takeIf { it.isNotBlank() }
        val label = data["stream_label"]?.asText()?.takeIf { it.isNotBlank() }

        // Fresh "t" every load - always start at the live edge, never at the
        // watch position saved by a previous session (see class doc).
        val dataUrl = "${apiUrl(id)}?t=${System.currentTimeMillis()}"
        return newLiveStreamLoadResponse(name, dataUrl, dataUrl) {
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
        // Live Tv 2 playlist channel: the stream url was already resolved from
        // the m3u during load; links are emitted directly from it.
        parseM3uRef(data)?.let { (playlistId, index) ->
            val pl = playlists().firstOrNull {
                it["playlist_id"]?.asText() == playlistId || it["title"]?.asText() == playlistId
            } ?: return false
            val link = pl["link"]?.asText()?.takeIf { it.startsWith("http") } ?: return false
            val entry = fetchM3u(link)?.getOrNull(index) ?: return false
            callback.invoke(
                newExtractorLink(name, entry.name, entry.url, linkType(entry.url, null)) {
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf("User-Agent" to appUserAgent)
                }
            )
            return true
        }

        // API live tv channel.
        val id = parseApiId(data) ?: return false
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
