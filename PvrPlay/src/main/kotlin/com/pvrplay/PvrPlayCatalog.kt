package com.pvrplay

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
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
 * Stream source extraction from the PvrPlay embed backend (embed.reelsdownload.online).
 *
 * The extraction mirrors the site's own player bundle (chunk
 * app/player/[...slug]/page-*.js), which fires EVERY extractor in PARALLEL and
 * merges the results - the extension now does exactly the same instead of a
 * sequential MovieBox -> HDVB -> CineVerse fallback chain that stalled on
 * long-running scrapes:
 *
 *   0.  GET /player/{id}[/{s}/{e}]?key=... -> the SSR page mints a signed
 *       extractTicket (\"extractTicket\":\"embed:k_....type|id|s|e.ts.sig\").
 *       Every extract endpoint accepts it as the "t" parameter (the player adds
 *       it to all of them), so the page is fetched once per episode click and
 *       the ticket cached for 10 minutes.
 *   1.  GET  /api/stream                -> {found, sources} (fast server path)
 *   2.  GET  /api/cineverse-extract     -> {found, sources}, carries subtitle tracks
 *   3.  GET  /api/vidrift-extract?mode=client -> {found, sources}; when found the
 *       server already resolved VidRift/Orion through its relay. The direct
 *       embed.vidrift.in boot/source dance is Cloudflare-gated for non browsers.
 *   4.  GET  /api/vsx-extract           -> {found, sources}
 *   5.  GET  /api/animesalt-extract     -> {found, sources} (needs title)
 *   6.  GET  /api/cinemaos-extract      -> newline separated {source:{...}} NDJSON
 *       objects (MovieBoxV2 mp4, multi audio, up to 4K), final object {done:true}.
 *       Site origin first (same endpoint is served there), embed host fallback.
 *   7.  GET  /api/moviebox              -> same NDJSON format (needs title)
 *   8.  POST /api/client-resolve         -> HDVB state loop: the server hands out
 *       fetch jobs (player page -> audio list -> playlists -> master m3u8), the
 *       client fetches them and posts the bodies back until {done:true}.
 *       CRITICAL: the browser filters the job's own User-Agent/Referer/Origin
 *       headers (fetch() forbids setting them) and sends ITS OWN instead, so the
 *       job hosts see Referer/Origin of the embed origin. Sending the job's
 *       headers verbatim (the old behaviour) got 1-2 byte anti-bot bodies
 *       ("7", "11") back and zero sources. Job fetches run through an
 *       unsafe-TLS client because the job hosts ship expired certificates.
 *   9.  "streamtape" typed sources are resolved at extract time through
 *       /api/streamtape-page (botlink HTML parsing), like the player does at
 *       play time.
 *
 * When everything fails, one retry wave (site retries every 4s while it shows
 * "Still searching") runs the cheap GET endpoints again.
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

    private fun node(text: String): JsonNode? = try {
        PvrPlayTmdb.mapper.readTree(text)
    } catch (_: Exception) {
        null
    }

    // ---------------- Signed extract ticket ----------------

    private const val TICKET_TTL_MS = 10 * 60 * 1000L
    private val tickets = ConcurrentHashMap<String, Pair<String, Long>>()

    /**
     * The player page mints a signed ticket per title/episode and the player adds
     * it ("t") to every extract request. Cached for 10 minutes per key; null when
     * the page cannot be fetched (all extract endpoints still answer without it).
     */
    suspend fun playerTicket(tmdbId: Int, season: Int?, episode: Int?): String? {
        val cacheKey = "$tmdbId/${season ?: 0}/${episode ?: 0}"
        tickets[cacheKey]?.let { (t, at) ->
            if (System.currentTimeMillis() - at < TICKET_TTL_MS) return t
        }
        val path = if (season != null && episode != null) "$tmdbId/$season/$episode" else "$tmdbId"
        val text = try {
            app.get(
                "$EMBED/player/$path?key=$PLAYER_KEY&close=1",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to (if (siteHost.isNotBlank()) "$siteHost/" else "$EMBED/"),
                ),
            ).text
        } catch (_: Exception) {
            return null
        }
        // The value sits inside a JSON string of the RSC flight payload, so the
        // quotes around it are escaped there; normalize, then read the field.
        val normalized = text.replace("\\\"", "\"")
        val ticket = Regex("\"extractTicket\":\"([^\"]+)\"").find(normalized)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() } ?: return null
        tickets[cacheKey] = ticket to System.currentTimeMillis()
        return ticket
    }

    /** Best effort pass activation for gated titles (the player posts it once). */
    suspend fun embedPass(ticket: String?, type: String, tmdbId: Int, season: Int?, episode: Int?) {
        if (ticket == null) return
        val body = PvrPlayTmdb.mapper.writeValueAsString(
            linkedMapOf<String, Any?>(
                "t" to ticket,
                "type" to type,
                "tmdbId" to tmdbId,
                "season" to season,
                "episode" to episode,
            )
        )
        try {
            app.post(
                "$EMBED/api/embed-pass",
                headers = mapOf("User-Agent" to UA, "Content-Type" to "application/json"),
                requestBody = body.toRequestBody("application/json".toMediaType()),
            )
        } catch (_: Exception) {
        }
    }

    // ---------------- Shared request helpers ----------------

    /** URL-encode every value; null/blank pairs are dropped. */
    fun params(vararg pairs: Pair<String, Any?>): String =
        pairs.filter { it.second != null && it.second.toString().isNotBlank() }
            .joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v.toString(), "UTF-8")}"
            }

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
        "Referer" to (if (siteHost.isNotBlank()) "$siteHost/" else "$EMBED/"),
    )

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
        val raw = s.path("url").asText("")
        // Some servers (AnimeSalt) hand out player-relative URLs that the embed
        // origin itself serves, e.g. /api/animesalt-extract?play=...&h=host.
        val url = when {
            raw.startsWith("http") -> raw
            raw.startsWith("/") && raw.length > 1 -> "$EMBED$raw"
            else -> return null
        }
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
            label = base,
            url = url,
            type = s.path("type").asText("").ifBlank { null },
            quality = quality.ifBlank { null },
            tracks = tracks,
        )
    }

    private fun sourcesOf(node: JsonNode?): List<SrcItem> =
        node?.path("sources")?.mapNotNull { srcFrom(it) }.orEmpty()

    // ---------------- Extractors (all fired in parallel by loadLinks) ----------------

    /**
     * {found, sources} JSON endpoints: stream, cineverse-extract, vidrift-extract,
     * vsx-extract, animesalt-extract.
     */
    suspend fun jsonExtract(name: String, q: String, referer: String, attempts: Int = 2): List<SrcItem> {
        repeat(attempts) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(1_500)
            val text = try {
                app.get("$EMBED/api/$name?$q", headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "application/json",
                    "Referer" to referer,
                )).text
            } catch (_: Exception) {
                return@repeat
            }
            val resp = node(text) ?: return@repeat
            if (!resp.path("found").asBoolean(false)) return@repeat
            val srcs = sourcesOf(resp)
            if (srcs.isNotEmpty()) return srcs
        }
        return emptyList()
    }

    /**
     * /api/cinemaos-extract (MovieBoxV2 mp4 servers, multi audio, up to 4K) and
     * /api/moviebox, both newline separated NDJSON of {source:{...}} objects with
     * a final {done:true} marker. The site origin serves cinemaos-extract too and
     * is tried first (it is the host the browser can always reach).
     */
    private suspend fun ndjsonExtract(
        endpoint: String,
        q: String,
        referer: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        hosts: List<String>,
        attemptsPerHost: Int = 2,
    ): List<SrcItem> {
        for (host in hosts) {
            repeat(attemptsPerHost) { attempt ->
                if (attempt > 0) kotlinx.coroutines.delay(1_000)
                val text = try {
                    app.get(
                        "$host/api/$endpoint?$q",
                        headers = if (host == EMBED) mapOf(
                            "User-Agent" to UA,
                            "Accept" to "application/json",
                            "Referer" to referer,
                        ) else siteHeaders(),
                    ).text
                } catch (_: Exception) {
                    return@repeat
                }
                if (!text.trimStart().startsWith("{")) return@repeat
                val out = mutableListOf<SrcItem>()
                for (obj in splitJsonObjects(text)) {
                    val parsed = node(obj) ?: continue
                    val source = parsed.get("source")
                    if (source != null && source.isObject) {
                        srcFrom(source)?.let { out.add(it) }
                    }
                }
                if (out.isNotEmpty()) return out.distinctBy { it.url }
            }
        }
        return emptyList()
    }

    suspend fun cinemaos(
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String?,
        title: String?,
        year: Int?,
        ticket: String?,
        referer: String,
    ): List<SrcItem> = ndjsonExtract(
        "cinemaos-extract",
        params(
            "type" to type,
            "tmdb_id" to tmdbId,
            "imdb_id" to imdbId,
            "title" to title,
            "year" to year,
            "season" to if (type == "tv") season else null,
            "episode" to if (type == "tv") episode else null,
            "t" to ticket,
        ),
        referer,
        tmdbId,
        season,
        episode,
        buildList {
            if (siteHost.isNotBlank()) add(siteHost)
            add(EMBED)
        },
    )

    /** /api/moviebox - the second MovieBox NDJSON endpoint (needs title). */
    suspend fun movieboxApi(
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String?,
        title: String?,
        year: Int?,
        ticket: String?,
        referer: String,
    ): List<SrcItem> {
        if (title.isNullOrBlank()) return emptyList()
        return ndjsonExtract(
            "moviebox",
            params(
                "type" to type,
                "tmdb_id" to tmdbId,
                "imdb_id" to imdbId,
                "title" to title,
                "year" to year,
                "season" to if (type == "tv") season else null,
                "episode" to if (type == "tv") episode else null,
                "t" to ticket,
            ),
            referer,
            tmdbId,
            season,
            episode,
            listOf(EMBED),
        )
    }

    // ---------------- HDVB client-resolve state loop ----------------

    /**
     * OkHttp client that accepts broken/expired TLS certificates. The HDVB job
     * hosts (slast430did.com, limtx454mso.com, ...) serve frequently broken or
     * expired certificates, which failed the TLS handshake of the normal client
     * and killed every HDVB source, so the client-resolve job fetches run through
     * this client. It is only used for job URLs handed out by the embed backend.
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
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private data class JobResult(val id: String, val status: Int, val url: String, val body: String)

    /**
     * One client-resolve fetch job. The browser fetch() API refuses to set
     * User-Agent / Referer / Origin / Cookie / Host / ... (forbidden header names),
     * so the player's job executor filters them out of the job spec and the
     * browser sends ITS OWN values instead - meaning the job hosts actually see
     * the embed origin as Referer/Origin. Sending the job's headers verbatim (as
     * this extension did before) got 1-2 byte anti-bot bodies ("7", "11") back
     * and zero HDVB sources. So: filter, then attach the embed origin identity.
     */
    private val forbiddenJobHeaders = Regex(
        "^(user-agent|referer|origin|cookie|host|connection|content-length|accept-encoding|accept-charset|dnt|te|trailer|transfer-encoding|upgrade|via|keep-alive|date|expect|sec-.*|proxy-.*)$",
        RegexOption.IGNORE_CASE,
    )

    private suspend fun runJob(job: JsonNode, deadline: Long): JobResult? {
        val jobUrl = job.path("url").asText("")
        if (!jobUrl.startsWith("https://")) return null
        val id = job.path("id").asText("")
        val isPost = job.path("method").asText("GET").equals("POST", true)
        val maxBytes = (job.path("maxBytes").asInt(262_144)).coerceIn(1_024, 1_048_576)

        val headers = mutableMapOf<String, String>(
            "User-Agent" to UA,
            "Referer" to "$EMBED/",
            "Origin" to EMBED,
        )
        val headersNode = job.get("headers")
        if (headersNode is com.fasterxml.jackson.databind.node.ObjectNode) {
            headersNode.fields().forEach { (k, v) ->
                if (v.isTextual && k.isNotBlank() && !forbiddenJobHeaders.matches(k)) headers[k] = v.asText()
            }
        }

        val bodyText = withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder().url(jobUrl)
                headers.forEach { (k, v) -> builder.header(k, v) }
                val request = if (isPost) {
                    val raw = job.get("body")?.asText("") ?: ""
                    builder.post(raw.toRequestBody("application/x-www-form-urlencoded".toMediaType())).build()
                } else {
                    builder.get().build()
                }
                unsafeClient.newCall(request).execute().use { resp ->
                    resp.code to (resp.body?.string() ?: "")
                }
            } catch (_: Exception) {
                0 to ""
            }
        }
        val (status, body) = bodyText
        return JobResult(id, status, jobUrl, body.take(maxBytes))
    }

    /**
     * HDVB multi audio HLS via the client-resolve state loop. The server hands
     * out small fetch jobs (player page -> audio list -> per-audio playlists ->
     * master m3u8); the client fetches them in parallel and posts the bodies back
     * until {done:true}. Rate limited jobs answer a 1-byte "7"; the server simply
     * re-issues those in the next round, so no local retry loop is needed - the
     * player does not do one either.
     */
    suspend fun hdvb(
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String?,
        title: String?,
        year: Int?,
        ticket: String?,
        referer: String,
        onSources: suspend (List<SrcItem>) -> Unit,
    ) {
        val q = params(
            "type" to type,
            "tmdb_id" to tmdbId,
            "season" to if (type == "tv") season else null,
            "episode" to if (type == "tv") episode else null,
            "imdb_id" to imdbId,
            "title" to title,
            "year" to year,
            "t" to ticket,
        )
        val deadline = System.currentTimeMillis() + 30_000

        var state: String? = null
        var results: List<Map<String, String>> = emptyList()

        repeat(8) {
            if (System.currentTimeMillis() > deadline) return
            val bodyText = PvrPlayTmdb.mapper.writeValueAsString(
                linkedMapOf<String, Any?>("state" to state, "results" to results)
            )
            val respText = try {
                app.post(
                    "$EMBED/api/client-resolve?$q",
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "application/json",
                        "Referer" to referer,
                        "Origin" to EMBED,
                        "Content-Type" to "application/json",
                    ),
                    requestBody = bodyText.toRequestBody("application/json".toMediaType()),
                ).text
            } catch (_: Exception) {
                return
            }
            val resp = node(respText) ?: return

            val srcs = sourcesOf(resp)
            if (srcs.isNotEmpty()) onSources(srcs)

            val jobs = resp.path("fetch")
            if (resp.path("done").asBoolean(false) || !jobs.isArray || jobs.isEmpty()) return

            state = resp.get("state")?.takeIf { !it.isNull }?.asText()
            val batch = jobs.take(12).mapNotNull { it.takeIf { j -> j.isObject } }
            if (batch.isEmpty()) return
            // Parallel fetches like the player's Promise.all; the server re-issues
            // anything rate limited.
            results = kotlinx.coroutines.coroutineScope {
                batch.map { job ->
                    async { runJob(job, deadline) }
                }.awaitAll().filterNotNull().map {
                    mapOf(
                        "id" to it.id,
                        "status" to it.status.toString(),
                        "url" to it.url,
                        "body" to it.body,
                    )
                }
            }
        }
    }

    // ---------------- Streamtape ----------------

    /**
     * "streamtape" typed sources carry an embed page code, not a playable file.
     * The player resolves them through /api/streamtape-page and parses the
     * botlink HTML. Done here once per source at extract time.
     */
    private fun streamtapeCode(url: String): String? =
        Regex("(?:streamtape\\.[a-z]+|advtpe\\.com)/e/([a-zA-Z0-9]+)", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1)

    private val streamtapeHosts = listOf("advtpe.com")

    suspend fun resolveStreamtape(
        src: SrcItem,
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        ticket: String?,
        referer: String,
    ): SrcItem? {
        val code = streamtapeCode(src.url) ?: return null
        val q = params(
            "type" to type,
            "tmdb_id" to tmdbId,
            "season" to if (type == "tv") season else null,
            "episode" to if (type == "tv") episode else null,
            "code" to code,
            "t" to ticket,
        )
        val text = try {
            app.get("$EMBED/api/streamtape-page?$q", headers = mapOf(
                "User-Agent" to UA,
                "Accept" to "application/json",
                "Referer" to referer,
            )).text
        } catch (_: Exception) {
            return null
        }
        val resp = node(text) ?: return null
        if (!resp.path("found").asBoolean(false)) return null
        val html = resp.path("html").asText("")

        // getElementById('botlink').innerHTML = 'A' + ('B').substring(x)...
        // Only the LAST occurrence is valid (the player uses the same rule).
        val pattern = Regex(
            "getElementById\\(['\"]botlink['\"]\\)\\.innerHTML\\s*=\\s*'([^']*)'\\s*\\+\\s*\\(\\s*'([^']*)'\\s*\\)((?:\\.substring\\(\\d+\\))*)"
        )
        val match = pattern.findAll(html).lastOrNull() ?: return null
        val (head, tail, subs) = match.destructured
        var rebuilt = tail
        Regex("\\.substring\\((\\d+)\\)").findAll(subs).forEach { m ->
            rebuilt = rebuilt.substring(m.groupValues[1].toIntOrNull()?.coerceAtLeast(0) ?: 0)
        }
        var link = head + rebuilt
        if (!link.startsWith("http")) {
            link = when {
                link.startsWith("//") -> "https:$link"
                link.startsWith("/") -> "$EMBED$link"
                else -> "https://$link"
            }
        }
        try {
            val u = java.net.URI(link)
            val newQuery = buildString {
                u.rawQuery?.takeIf { it.isNotBlank() }?.let { append(it) }
                if (isNotEmpty()) append('&')
                append("stream=1")
            }
            val finalUrl = java.net.URI(
                u.scheme, u.userInfo, streamtapeHosts[0], u.port, u.path, newQuery, u.fragment,
            ).toString()
            return src.copy(url = finalUrl, type = "mp4", quality = src.quality)
        } catch (_: Exception) {
        }
        return null
    }

    // ---------------- Emission ----------------

    private fun qualityOf(q: String?): Int {
        val n = q?.trim()?.trimEnd('p', 'P')?.toIntOrNull() ?: 0
        return if (n > 0) n else Qualities.Unknown.value
    }

    private fun linkType(t: String?): ExtractorLinkType =
        if (t.equals("mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8

    /** Emit one resolved source as extractor link + subtitle files. */
    suspend fun emit(
        src: SrcItem,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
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
