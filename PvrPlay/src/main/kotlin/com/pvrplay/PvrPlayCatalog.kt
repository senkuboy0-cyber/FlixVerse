package com.pvrplay

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Main page catalogs for PvrPlay.
 *
 * The site renders these pages from the TMDB API directly (its player bundle embeds
 * a public TMDB key and calls api.themoviedb.org/3 with language=en-US), so this
 * extension reads the exact same endpoints instead of scraping shimmer skeletons:
 *   Movies    -> /movie/now_playing                     (site "All Movies" grid)
 *   TV Shows  -> /tv/popular                            (site "All TV Shows" grid)
 *   Trending  -> /trending/all/week                     (site "TRENDING THIS WEEK")
 *   Platform  -> /discover/{movie,tv}?with_watch_providers=ID&watch_region=US
 *   Genre     -> /discover/{movie,tv}?with_genres=ID&sort_by=popularity.desc
 *
 * Platform and genre pages show movie AND series sections, so both discover calls
 * are merged into one page. itemToSearchResult builds the short site URL
 * /movie/{id} or /tv/{id}; the site parses the trailing number as the TMDB id.
 */
object PvrPlayCatalog {
    private const val API = PvrPlayTmdb.API
    private const val KEY = PvrPlayTmdb.KEY
    const val IMG_POSTER = "https://image.tmdb.org/t/p/w342"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val headers = mapOf("User-Agent" to UA, "Accept" to "application/json")

    /** One TMDB list call; null when the network or parsing fails. */
    private suspend fun tmdbList(path: String): JsonNode? = try {
        val url = StringBuilder("$API$path")
        url.append(if (path.contains('?')) '&' else '?')
        url.append("api_key=").append(KEY).append("&language=en-US")
        mapperNode(app.get(url.toString(), headers = headers).text)
    } catch (_: Exception) {
        null
    }

    private fun mapperNode(text: String): JsonNode? = try {
        PvrPlayTmdb.mapper.readTree(text)
    } catch (_: Exception) {
        null
    }

    /** Convert a TMDB item node to a cloudstream search result with the short site URL. */
    fun itemToSearchResult(provider: MainAPI, item: JsonNode, fallbackType: String?): SearchResponse? {
        val id = item.path("id").asInt(0)
        if (id <= 0) return null

        val mediaType = item.path("media_type").asText("").ifBlank { fallbackType.orEmpty() }
        // Skip non movie/tv entries (person results from multi search, etc.).
        if (mediaType.isNotBlank() && !mediaType.equals("movie", true) && !mediaType.equals("tv", true)) return null
        val isTv = when {
            mediaType.equals("tv", true) -> true
            mediaType.equals("movie", true) -> false
            item.has("first_air_date") && item.has("name") && !item.has("title") -> true
            else -> false
        }
        val title = item.path("title").asText("").ifBlank { item.path("name").asText("") }.trim()
        if (title.isBlank()) return null

        val href = if (isTv) "${provider.mainUrl}/tv/$id" else "${provider.mainUrl}/movie/$id"
        val poster = item.path("poster_path").asText("")
            .takeIf { it.isNotBlank() }?.let { "$IMG_POSTER$it" }
        val year = (item.path("release_date").asText("")
            .ifBlank { item.path("first_air_date").asText("") }).take(4).toIntOrNull()

        return if (isTv) {
            provider.newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            provider.newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun hasMore(node: JsonNode?, page: Int): Boolean {
        val total = node?.path("total_pages")?.asInt(1) ?: 1
        return page < total.coerceAtMost(500)
    }

    /** One TMDB endpoint, one list. */
    private suspend fun single(
        base: MainAPI,
        path: String,
        page: Int,
        fallbackType: String?,
    ): Pair<List<SearchResponse>, Boolean> {
        val node = tmdbList("$path?page=$page")
        val items = node?.path("results")?.mapNotNull { itemToSearchResult(base, it, fallbackType) }.orEmpty()
        return items to (items.isNotEmpty() && hasMore(node, page))
    }

    /** Two TMDB endpoints (movie + tv), one merged list. */
    private suspend fun merged(
        base: MainAPI,
        moviePath: String,
        tvPath: String,
        page: Int,
    ): Pair<List<SearchResponse>, Boolean> {
        val movieNode = tmdbList("$moviePath&page=$page")
        val tvNode = tmdbList("$tvPath&page=$page")
        val items = (movieNode?.path("results")?.mapNotNull { itemToSearchResult(base, it, "movie") }.orEmpty()) +
            (tvNode?.path("results")?.mapNotNull { itemToSearchResult(base, it, "tv") }.orEmpty())
        return items to (items.isNotEmpty() && (hasMore(movieNode, page) || hasMore(tvNode, page)))
    }

    /** Main page entry: data is one of the mainPage data strings. */
    suspend fun catalogPage(provider: MainAPI, data: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val clean = data.trim()
        return when {
            clean == "movies" -> single(provider, "/movie/now_playing", page, "movie")
            clean == "tv-shows" -> single(provider, "/tv/popular", page, "tv")
            clean == "trending" -> single(provider, "/trending/all/week", page, null)
            clean.startsWith("platform/") -> {
                val providerId = clean.substringAfter("platform/").substringBefore('?').trim()
                if (providerId.toIntOrNull() == null) emptyList<SearchResponse>() to false
                else merged(
                    provider,
                    "/discover/movie?with_watch_providers=$providerId&watch_region=US&sort_by=popularity.desc",
                    "/discover/tv?with_watch_providers=$providerId&watch_region=US&sort_by=popularity.desc",
                    page,
                )
            }
            clean.startsWith("genre/") -> {
                val genre = clean.substringAfter("genre/").substringBefore('?').trim()
                if (genre.toIntOrNull() == null) emptyList<SearchResponse>() to false
                else merged(
                    provider,
                    "/discover/movie?with_genres=$genre&sort_by=popularity.desc",
                    "/discover/tv?with_genres=$genre&sort_by=popularity.desc",
                    page,
                )
            }
            else -> emptyList<SearchResponse>() to false
        }
    }

    /** Site search API (TMDB multi search on the site backend). */
    suspend fun siteSearch(provider: MainAPI, query: String, page: Int): Pair<List<SearchResponse>, Int> {
        val text = try {
            app.get(
                "${provider.mainUrl}/api/search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page",
                headers = headers,
            ).text
        } catch (_: Exception) {
            return emptyList<SearchResponse>() to 1
        }
        val node = mapperNode(text)
        val items = node?.path("results")
            ?.mapNotNull { itemToSearchResult(provider, it, null) }
            .orEmpty()
        val totalPages = node?.path("total_pages")?.asInt(1) ?: 1
        return items to totalPages
    }
}

/**
 * Stream source extraction from the embed player backend (embed.reelsdownload.online).
 *
 * Host routing: the site origin (provider.mainUrl) also serves /api/cinemaos-extract
 * and /api/subs/vtt, so it is tried FIRST for MovieBox sources and subtitle URLs;
 * the embed host is the fallback. /api/cineverse-extract and /api/client-resolve
 * only exist on the embed host. Every request sends the Referer of the real player
 * iframe the site embeds: /player/{id}[/season/episode]?key=$PLAYER_KEY&close=1.
 *
 * Verified endpoints (movie and series):
 *   GET  /api/cineverse-extract  -> {found, sources:[{url,type,quality,label,tracks[]}]}
 *       HLS server, carries subtitle tracks. Its playback token is signed for the
 *       site scraper IP, so it may remote-error; emitted last but ALWAYS tried.
 *   GET  /api/cinemaos-extract   -> newline separated JSON objects, one MovieBoxV2
 *       mp4 source per object (multi audio, up to 4K), last object {done:true}.
 *       The mp4 CDN answers 429 to requests carrying a Referer, so these links
 *       are emitted without one. Every host is tried twice: the first request
 *       can lose a server-side scrape race and answer with only {done:true}.
 *   POST /api/client-resolve     -> state loop; the server hands the client small
 *       fetch jobs (HDVB player page -> audio list -> per-audio playlists ->
 *       master m3u8), the client fetches them and posts the bodies back until
 *       {done:true}. Rate limited jobs answer a 1-byte "7" and are retried.
 *       The job hosts (slast430did.com, limtx454mso.com, ...) are third-party
 *       CDNs with frequently broken certificates - slast430did.com has been
 *       serving an EXPIRED cert since 2026-11-18, which failed the TLS handshake
 *       of the normal client and killed every HDVB source - so job fetches run
 *       through an unsafe-TLS client that accepts expired certificates. The
 *       final m3u8 token is signed for the fetching client IP, so playback
 *       works from the same device. Multi audio HLS (Hindi, Bengali, Tamil,
 *       Telugu, Kannada, Malayalam, ...). Titles HDVB does not carry answer
 *       "Video Not Found" on the player page job and yield no sources.
 */
object PvrPlaySources {
    const val EMBED = "https://embed.reelsdownload.online"
    const val PLAYER_KEY = "k_bf0ab0853bce46e3d90b256b"

    /**
     * Site origin, set by the provider on init. It also serves
     * /api/cinemaos-extract and /api/subs/vtt, so it is tried first for MovieBox
     * sources and subtitles; the embed host stays the fallback.
     */
    var siteHost: String = ""

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    data class SubTrack(val url: String, val label: String)
    data class SrcItem(
        val label: String,
        val url: String,
        val type: String?,
        val quality: String?,
        val tracks: List<SubTrack> = emptyList(),
    )

    /**
     * Referer the embed APIs expect: the exact player iframe URL the site embeds
     * (tv: /player/{id}/{season}/{episode}?key=...&close=1, movie: /player/{id}?key=...&close=1).
     */
    fun playerReferer(tmdbId: Int, season: Int?, episode: Int?): String =
        if (season != null && episode != null) "$EMBED/player/$tmdbId/$season/$episode?key=$PLAYER_KEY&close=1"
        else "$EMBED/player/$tmdbId?key=$PLAYER_KEY&close=1"

    fun embedHeaders(tmdbId: Int, season: Int?, episode: Int?): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json",
        "Referer" to playerReferer(tmdbId, season, episode),
    )

    private fun siteHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json",
        "Referer" to "$siteHost/",
    )

    private fun node(text: String): JsonNode? = try {
        PvrPlayTmdb.mapper.readTree(text)
    } catch (_: Exception) {
        null
    }

    /**
     * Split a stream of adjacent JSON objects (separated by nothing, spaces or
     * newlines) into single-object strings. readTree(String) only parses the first
     * root value, so this split is required to read every {source:{...}} object.
     */
    private fun splitJsonObjects(text: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var inString = false
        var escaped = false
        var start = -1
        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth++ == 0) start = i
                }
                '}' -> {
                    if (depth > 0 && --depth == 0 && start >= 0) {
                        out.add(text.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return out
    }

    private fun srcFrom(s: JsonNode): SrcItem? {
        val url = s.path("url").asText("")
        if (!url.startsWith("http")) return null
        val scraper = s.path("scraperName").asText("").trim()
        val rawLabel = s.path("label").asText("").trim()
        val quality = s.path("quality").asText("").trim()
        // Unique display name per source. Quality is deliberately NOT written into
        // the name: the app renders its own quality tag from ExtractorLink.quality,
        // and writing it here too showed it twice.
        val base = when {
            scraper.isBlank() -> rawLabel
            rawLabel.isBlank() -> scraper
            rawLabel.startsWith(scraper) -> rawLabel
            else -> "$scraper $rawLabel"
        }.ifBlank { s.path("id").asText("").ifBlank { "Server" } }
        val label = base
        val tracks = s.path("tracks")
            .mapNotNull { t ->
                val tUrl = t.path("url").asText("")
                val abs = when {
                    tUrl.startsWith("http") -> tUrl
                    // Subtitle endpoints are relative; the site origin serves /api/subs/vtt.
                    tUrl.startsWith("/") -> if (siteHost.isNotBlank()) "$siteHost$tUrl" else "$EMBED$tUrl"
                    else -> return@mapNotNull null
                }
                val lang = t.path("lang").asText("").trim()
                SubTrack(abs, t.path("label").asText("").trim().ifBlank { lang.ifBlank { "Subtitle" } })
            }
        return SrcItem(
            label = label,
            url = url,
            type = s.path("type").asText("").ifBlank { null },
            quality = quality.ifBlank { null },
            tracks = tracks,
        )
    }

    private fun sourcesOf(node: JsonNode?): List<SrcItem> =
        node?.path("sources")?.mapNotNull { srcFrom(it) }.orEmpty()

    private fun query(type: String, tmdbId: Int, season: Int?, episode: Int?): String = buildString {
        append("type=").append(type).append("&tmdb_id=").append(tmdbId)
        if (type == "tv" && season != null && episode != null) {
            append("&season=").append(season).append("&episode=").append(episode)
        }
    }

    /** CineVerse HLS server; carries the subtitle tracks. Embed host only. */
    suspend fun cineverse(type: String, tmdbId: Int, season: Int?, episode: Int?): List<SrcItem> {
        val q = query(type, tmdbId, season, episode)
        repeat(3) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(2_000)
            val text = try {
                app.get("$EMBED/api/cineverse-extract?$q", headers = embedHeaders(tmdbId, season, episode)).text
            } catch (_: Exception) {
                return@repeat
            }
            val srcs = sourcesOf(node(text))
            if (srcs.isNotEmpty()) return srcs
        }
        return emptyList()
    }

    /**
     * MovieBoxV2 mp4 servers (multi audio, up to 4K). The response is a stream of
     * JSON objects separated by newlines, each {source:{...}} plus a final
     * {done:true} marker, so every object is split out before parsing.
     * The site origin serves the same endpoint and is tried first (it is the host
     * the browser can always reach); the embed host is the fallback.
     */
    suspend fun moviebox(type: String, tmdbId: Int, season: Int?, episode: Int?): List<SrcItem> {
        val q = query(type, tmdbId, season, episode)
        val hosts = buildList {
            if (siteHost.isNotBlank()) add(siteHost)
            add(EMBED)
        }
        for (host in hosts) {
            repeat(2) { attempt ->
                if (attempt > 0) kotlinx.coroutines.delay(1_000)
                val text = try {
                    app.get(
                        "$host/api/cinemaos-extract?$q",
                        headers = if (host == EMBED) embedHeaders(tmdbId, season, episode) else siteHeaders(),
                    ).text
                } catch (_: Exception) {
                    return@repeat
                }
                if (!text.trimStart().startsWith("{")) return@repeat
                val out = mutableListOf<SrcItem>()
                for (obj in splitJsonObjects(text)) {
                    val node = node(obj) ?: continue
                    val source = node.get("source")
                    if (source != null && source.isObject) {
                        srcFrom(source)?.let { out.add(it) }
                    }
                }
                if (out.isNotEmpty()) return out.distinctBy { it.url }
            }
        }
        return emptyList()
    }

    /**
     * OkHttp client that accepts broken/expired TLS certificates. The HDVB player
     * host (slast430did.com) serves an expired certificate, which failed the
     * handshake of the normal client and killed every HDVB source, so the
     * client-resolve job fetches run through this client. It is only used for
     * job URLs handed out by the embed backend.
     */
    private val unsafeClient: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    /** Blocking GET/POST through [unsafeClient], wrapped for coroutines. */
    private suspend fun unsafeFetch(url: String, headers: Map<String, String>, method: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder().url(url).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }
                val request = if (method.equals("POST", true)) {
                    builder.post(ByteArray(0).toRequestBody(null)).build()
                } else {
                    builder.get().build()
                }
                unsafeClient.newCall(request).execute().use { it.body?.string() }
            } catch (_: Exception) {
                null
            }
        }

    /**
     * HDVB multi audio HLS via the client-resolve state loop (best effort).
     * The server gives fetch jobs; we fetch them and post the bodies back.
     */
    suspend fun hdvb(
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String?,
        title: String?,
        year: Int?,
    ): List<SrcItem> {
        val q = buildString {
            append(query(type, tmdbId, season, episode))
            imdbId?.takeIf { it.isNotBlank() }?.let { append("&imdb_id=").append(URLEncoder.encode(it, "UTF-8")) }
            title?.takeIf { it.isNotBlank() }?.let { append("&title=").append(URLEncoder.encode(it, "UTF-8")) }
            year?.let { append("&year=").append(it) }
        }

        val collected = mutableListOf<SrcItem>()
        var state: String? = null
        var results: List<Map<String, String>> = emptyList()
        val deadline = System.currentTimeMillis() + 45_000

        repeat(12) {
            if (System.currentTimeMillis() > deadline) return collected
            val bodyText = PvrPlayTmdb.mapper.writeValueAsString(
                linkedMapOf<String, Any?>("state" to state, "results" to results)
            )
            val respText = try {
                app.post(
                    "$EMBED/api/client-resolve?$q",
                    headers = embedHeaders(tmdbId, season, episode) + mapOf("Origin" to EMBED),
                    requestBody = bodyText.toRequestBody("application/json".toMediaType()),
                ).text
            } catch (_: Exception) {
                return collected
            }
            val resp = node(respText) ?: return collected

            collected += sourcesOf(resp)

            val jobs = resp.path("fetch")
            if (resp.path("done").asBoolean(false) || !jobs.isArray || jobs.isEmpty()) return collected

            state = resp.get("state")?.takeIf { !it.isNull() }?.asText()
            results = jobs.mapNotNull { job ->
                val jobUrl = job.path("url").asText("")
                if (!jobUrl.startsWith("https://")) return@mapNotNull null

                val jobHeaders = mutableMapOf<String, String>()
                val headersNode = job.get("headers")
                if (headersNode is com.fasterxml.jackson.databind.node.ObjectNode) {
                    headersNode.fields().forEach { (k, v) ->
                        if (v.isTextual && k.isNotBlank()) jobHeaders[k] = v.asText()
                    }
                }

                // The server rate limits job fetches with a 1-byte "7" body.
                // Slow down between fetches and retry the throttled ones.
                // The job hosts ship broken/expired certificates (see unsafeClient),
                // so the fetches go through the unsafe-TLS client, not `app`.
                var jobBody = ""
                var attempts = 0
                while (attempts < 3) {
                    kotlinx.coroutines.delay(1_000)
                    attempts++
                    val fetched = unsafeFetch(
                        jobUrl,
                        jobHeaders,
                        job.path("method").asText("GET"),
                    )
                    if (fetched.isNullOrEmpty()) break
                    jobBody = fetched
                    if (jobBody.trim() != "7") break
                    kotlinx.coroutines.delay(1_500)
                }
                mapOf(
                    "id" to job.path("id").asText(""),
                    "status" to "200",
                    "url" to jobUrl,
                    "body" to jobBody.take(1_048_576),
                )
            }
        }
        return collected
    }

    private fun qualityOf(q: String?): Int {
        val n = q?.trim()?.trimEnd('p', 'P')?.toIntOrNull() ?: 0
        return if (n > 0) n else Qualities.Unknown.value
    }

    private fun linkType(t: String?): ExtractorLinkType =
        if (t.equals("mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8

    /** Emit one resolved source list as extractor links + subtitle files. */
    suspend fun emit(
        sources: List<SrcItem>,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        for (src in sources) {
            for (track in src.tracks) {
                subtitleCallback(newSubtitleFile(track.label, track.url))
            }
            // The mp4 CDN answers 429 to any non-empty Referer, so direct files
            // get an empty one; HLS playlists use the embed player referer.
            val linkReferer = if (src.type.equals("mp4", true)) "" else referer
            callback(
                newExtractorLink(
                    source = "PvrPlay",
                    name = src.label,
                    url = src.url,
                    type = linkType(src.type),
                ) {
                    this.referer = linkReferer
                    this.quality = qualityOf(src.quality)
                }
            )
        }
    }
}
