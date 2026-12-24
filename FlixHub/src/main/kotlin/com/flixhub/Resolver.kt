package com.flixhub

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import org.json.JSONArray
import org.json.JSONObject

/**
 * flixhub.us stream resolvers - one file per level of the site's watch page:
 *
 * - Rift        embed.vidrift.net player reached with parent=flixhub.us
 * - NetOut      GitHub-backed playlists (multi-audio masters)
 * - VersePlay   wrapper page whose buttons point at third-party embeds
 * - Vidly       Next.js player with a sealed session token
 *
 * The third-party embed platforms behind VersePlay live in Extractor.kt.
 */

// =====================================================================================
// Rift - embed.vidrift.net with parent=flixhub.us
// =====================================================================================

object VidriftResolver {
    const val EMBED = "https://embed.vidrift.net"
    private const val PARENT = "flixhub.us"

    // One browser identity everywhere: page, api, and the CDN requests the
    // player makes - the CDNs 403/404 anything that does not look like this.
    const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // Header shape that the WAF in front of /api/* accepts (verified live)
    private val xhrHeaders = mapOf(
        "User-Agent" to BROWSER_UA,
        "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin"
    )

    // The embed page is rejected with 403 unless it looks like the iframe
    // navigation a real browser sends when flixhub.us loads the player
    // (User-Agent + Referer alone are NOT enough - verified live).
    private val docHeaders = mapOf(
        "User-Agent" to BROWSER_UA,
        "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "https://$PARENT/",
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "cross-site",
        "Upgrade-Insecure-Requests" to "1"
    )

    /** Display names copied from the player's own providerLabel() map; unknown names fall back to capitalized ids. */
    private val serverLabels = mapOf(
        "bigbang" to "BigBang", "polaris" to "Polaris", "vexon" to "Vexon", "evion" to "Evion",
        "orion" to "Orion", "prime" to "Prime", "turbo" to "Turbo", "selfhost" to "Direct",
        "cine" to "Cine", "comet" to "Comet", "atlas" to "Atlas", "anime" to "Anime",
        "animedub" to "Anime Dub", "titan" to "Titan", "lyra" to "Lyra", "vela" to "Vela",
        "iarch" to "Hindi"
    )

    class SubTrack(
        val code: String?,
        val label: String?,
        val lang: String?,
        val url: String?
    )

    class Stream(
        val name: String?,      // language variant: "Tamil", "Hindi", "Multi-audio", ...
        val url: String?,       // direct stream url (may be relative for same-origin proxies)
        val proxyUrl: String?,  // proxy url used when the direct one is empty
        val provider: String?,  // display name of the serving provider, e.g. "Lyra"
        val type: String?       // "hls" | "mp4"
    )

    class SourceResult(
        val source: String?,    // provider that actually answered (may differ from the one asked)
        val maxRes: Int?,       // e.g. 1080
        val streams: List<Stream>,
        val subtitles: List<SubTrack>
    )

    class EmbedData(
        val playbackToken: String?,
        val bigbangUrl: String?,
        val bigbangFallback: String?,
        val subtitleTracks: List<SubTrack>,
        val bigbangSubtitles: List<SubTrack>,
        val off: List<String>,
        val provider: String?,
        val evionUrl: String?,
        val vexonUrl: String?,
        val selfhostUrl: String?
    )

    fun embedUrl(type: String, tmdbId: Int, season: Int, episode: Int): String =
        if (type == "tv") "$EMBED/embed/tv/$tmdbId/$season/$episode" else "$EMBED/embed/movie/$tmdbId"

    /** Relative urls (subtitles, /api/orion proxies) live on the embed host. */
    fun absolutize(url: String?): String? = when {
        url.isNullOrBlank() -> null
        url.startsWith("http") -> url
        url.startsWith("/") -> EMBED + url
        else -> null
    }

    private fun JSONObject.str(key: String): String? =
        optString(key, "").takeIf { it.isNotBlank() && it != "null" }

    private fun JSONArray?.ofObjects(): List<JSONObject> =
        this?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } } ?: emptyList()

    private fun JSONArray?.ofStrings(): List<String> =
        this?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } } } ?: emptyList()

    private fun JSONArray?.subTracks(): List<SubTrack> = ofObjects().map { o ->
        SubTrack(o.str("code"), o.str("label"), o.str("lang"), o.str("url"))
    }

    // ---------------- Step 1: embed page ----------------
    suspend fun fetchEmbed(type: String, tmdbId: Int, season: Int, episode: Int): EmbedData? {
        val url = embedUrl(type, tmdbId, season, episode)
        var page = runCatching { app.get(url, headers = docHeaders) }.getOrNull()
        if (page != null && (page.text.contains("Just a moment") || page.text.contains("challenge-platform"))) {
            // Rare: an interstitial challenge - let CloudflareKiller clear it
            runCatching { page = app.get(url, headers = docHeaders, interceptor = CloudflareKiller()) }.getOrNull()
        }
        val html = page?.text ?: return null

        // One inline script holds both: var subtitleTracks = [...];var embedMeta = {...};
        // anchored to the closing tag so the greedy meta group cannot run past this script
        val m = Regex("var\\s+subtitleTracks\\s*=\\s*(\\[.*?\\]);\\s*var\\s+embedMeta\\s*=\\s*(\\{.*?\\});\\s*</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html) ?: return null
        val subs = runCatching { JSONArray(m.groupValues[1]) }.getOrNull() ?: JSONArray()
        val meta = runCatching { JSONObject(m.groupValues[2]) }.getOrNull() ?: return null

        return EmbedData(
            playbackToken = meta.str("playbackToken"),
            bigbangUrl = meta.str("bigbangUrl"),
            bigbangFallback = meta.str("bigbangFallback"),
            subtitleTracks = subs.subTracks(),
            bigbangSubtitles = meta.optJSONArray("bigbangSubtitles").subTracks(),
            off = meta.optJSONArray("off").ofStrings(),
            provider = meta.str("provider"),
            evionUrl = meta.str("evionUrl"),
            vexonUrl = meta.str("vexonUrl"),
            selfhostUrl = meta.str("selfhostUrl")
        )
    }

    // ---------------- Step 2: the provider cascade ----------------
    /** Same order the player script builds: base list, extra sources when their url exists, the hinted provider first. */
    fun providerList(d: EmbedData): List<String> {
        val providers = mutableListOf("orion", "vela", "titan", "atlas", "lyra", "iarch")

        if (!d.evionUrl.isNullOrBlank()) providers.add("evion")
        if (!d.vexonUrl.isNullOrBlank()) providers.add("vexon")
        if (!d.selfhostUrl.isNullOrBlank()) providers.add("selfhost")

        // Whatever provider the embed page hints at goes first - including
        // names this build has never seen, so brand new servers work without
        // an extension update.
        d.provider?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() && it.matches(Regex("[a-z0-9_-]+")) }
            ?.let { hinted ->
                providers.remove(hinted)
                providers.add(0, hinted)
            }

        // off: providers disabled for this title; the hinted provider survives anyway (player rule)
        return providers.filter { p -> p !in d.off || p == d.provider }
    }

    /** Server display name straight from the JSON provider fields (stream first, then response source). */
    fun serverName(fromResponse: String?, fromStream: String?): String {
        val raw = (fromStream ?: fromResponse)?.trim()?.takeIf { it.isNotBlank() } ?: return "Server"
        return serverLabels[raw.lowercase()] ?: raw.replaceFirstChar { it.uppercase() }
    }

    /** Player rule: the direct url wins, otherwise the proxy. */
    fun streamUrl(s: Stream): String? = when {
        !s.url.isNullOrBlank() -> absolutize(s.url)
        else -> absolutize(s.proxyUrl)
    }

    // ---------------- Step 3: /api/source ----------------
    suspend fun fetchSource(
        d: EmbedData,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        provider: String
    ): SourceResult? {
        val token = d.playbackToken ?: return null
        val path = if (type == "tv") "tv/$tmdbId/$season/$episode" else "movie/$tmdbId"
        val url = "$EMBED/api/source/$path" +
            "?token=${java.net.URLEncoder.encode(token, "UTF-8")}" +
            "&provider=$provider&parent=$PARENT"
        val res = runCatching {
            app.get(url, headers = xhrHeaders + mapOf("Origin" to EMBED, "Referer" to embedUrl(type, tmdbId, season, episode)))
        }.getOrNull() ?: return null

        val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return null
        if (!obj.optBoolean("success", false)) return null

        return SourceResult(
            source = obj.str("source"),
            maxRes = obj.optInt("maxRes", 0).takeIf { it > 0 },
            streams = obj.optJSONArray("streams").ofObjects().map { s ->
                Stream(s.str("name"), s.str("url"), s.str("proxyUrl"), s.str("provider"), s.str("type"))
            },
            subtitles = obj.optJSONArray("subtitles").subTracks()
        )
    }
}

// =====================================================================================
// NetOut - GitHub-backed playlists (embed vidout.pages.dev)
// =====================================================================================

object NetOutResolver {
    private const val GH = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main"

    // Common two-letter subtitle codes -> display names (rest fall back to the code)
    val langNames = mapOf(
        "en" to "English", "hi" to "Hindi", "bn" to "Bengali", "ta" to "Tamil", "te" to "Telugu",
        "ml" to "Malayalam", "kn" to "Kannada", "mr" to "Marathi", "pa" to "Punjabi", "ur" to "Urdu",
        "ar" to "Arabic", "de" to "German", "es" to "Spanish", "fr" to "French", "id" to "Indonesian",
        "it" to "Italian", "ja" to "Japanese", "ko" to "Korean", "ms" to "Malay", "nl" to "Dutch",
        "pt" to "Portuguese", "ru" to "Russian", "th" to "Thai", "tr" to "Turkish", "vi" to "Vietnamese",
        "zh" to "Chinese", "fa" to "Persian", "pl" to "Polish", "he" to "Hebrew"
    )

    // The /hls3/ CDN origin rotates; evdomain.txt in the api repo always has
    // the current one. Cached for a few minutes per process.
    @Volatile private var evDomainCache: String? = null
    @Volatile private var evDomainAt: Long = 0

    suspend fun evDomain(): String? {
        evDomainCache?.let { cached ->
            if (System.currentTimeMillis() - evDomainAt < 10 * 60 * 1000) return cached
        }
        return runCatching {
            val t = app.get("$GH/evdomain.txt").text.trim()
            if (t.startsWith("http")) {
                evDomainCache = t.trimEnd('/')
                evDomainAt = System.currentTimeMillis()
                evDomainCache
            } else null
        }.getOrNull()
    }

    /** /hls3/ links get the rotating CDN origin; everything else stays untouched. */
    suspend fun applyEvDomain(url: String): String {
        if (!url.contains("/hls3/")) return url
        val domain = evDomain() ?: return url
        return Regex("^https?://[^/]+").replace(url, domain)
    }

    /**
     * Direct playlist url for one episode (or the whole movie), or null when
     * the title is not on NetOut (older titles often are not).
     */
    suspend fun streamUrl(type: String, tmdbId: Int, season: Int, episode: Int): String? {
        val raw = runCatching {
            if (type == "tv") {
                val body = app.get("$GH/hls/tv/$tmdbId/S${season}.json").text
                JSONObject(body).optString(episode.toString(), "").ifBlank { null }
            } else {
                app.get("$GH/hls/movie/$tmdbId").text.trim().ifBlank { null }
            }
        }.getOrNull() ?: return null
        if (!raw.startsWith("http")) return null
        return applyEvDomain(raw)
    }

    /** Quality label parsed from the playlist url (e.g. .../index-s1080p... -> "1080p"), if present. */
    fun qualityFromUrl(url: String): String? =
        Regex("(\\d{3,4})p").find(url)?.groupValues?.get(1)?.let { "${it}p" }
            ?: Regex("[s/-](\\d{3,4})/").find(url)?.groupValues?.get(1)?.let { "${it}p" }

    class SubEntry(val label: String, val url: String)

    /**
     * Every subtitle url baked into the api repo for this target. The player
     * itself tries three layouts, so all of them are read and merged:
     *   sub/movie/{id}/subtitles.json            {"subtitles": {"en": url, ...}}
     *   sub/tv/{id}/{season}/{episode}/subtitles.json
     *   sub/tv/{id}/{season}/endpoints.json      {"<lang>": "<stem ending in .>", ...}
     *   sub/tv/{id}/{season}/endpoint            plain-text base with the episode inserted
     */
    suspend fun subtitles(type: String, tmdbId: Int, season: Int, episode: Int): List<SubEntry> {
        val out = LinkedHashMap<String, String>()

        fun add(label: String, url: String) {
            if (url.startsWith("http")) out[label] = url
        }

        val direct = if (type == "tv") {
            "$GH/sub/tv/$tmdbId/$season/$episode/subtitles.json"
        } else {
            "$GH/sub/movie/$tmdbId/subtitles.json"
        }
        runCatching {
            val obj = JSONObject(app.get(direct).text)
            val subs = obj.optJSONObject("subtitles")
            if (subs != null) {
                for (key in subs.keys()) {
                    val link = subs.optString(key, "")
                    add(langNames[key] ?: key.uppercase(), link)
                }
            }
        }

        if (type == "tv") {
            // per-episode stems: value already ends in a dot, language + .srt are appended
            runCatching {
                val obj = JSONObject(app.get("$GH/sub/tv/$tmdbId/$season/endpoints.json").text)
                for (key in obj.keys()) {
                    val stem = obj.optString(key, "")
                    if (stem.startsWith("http")) {
                        add(
                            langNames[key] ?: key.uppercase(),
                            "${stem}${key}.srt"
                        )
                    }
                }
            }
            // season-level base url, episode number is inserted
            runCatching {
                val base = app.get("$GH/sub/tv/$tmdbId/$season/endpoint").text.trim()
                if (base.startsWith("http")) {
                    add(
                        "Subtitles",
                        if (base.contains("%d") || base.contains("{ep}")) base else "$base$episode.srt"
                    )
                }
            }
        }

        return out.map { (label, url) -> SubEntry(label, url) }
    }

    /**
     * Wyzie caption index by IMDb id (the same source the NetOut player uses).
     * Entries carry a release name and sometimes a language; both become labels.
     */
    suspend fun wyzieSubs(imdbId: String?, type: String, season: Int, episode: Int): List<SubEntry> {
        if (imdbId.isNullOrBlank() || !imdbId.startsWith("tt")) return emptyList()
        val url = "https://subtitles.vidy.st/search?id=$imdbId" +
            if (type == "tv") "&season=$season&episode=$episode" else ""
        val arr = runCatching { JSONArray(app.get(url).text) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val link = o.optString("url", "").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val lang = o.optString("lang", "").takeIf { it.isNotBlank() }
            val name = o.optString("name", "").takeIf { it.isNotBlank() }
            SubEntry(langNames[lang] ?: lang ?: name ?: "Subtitle", link)
        }
    }
}

// =====================================================================================
// VersePlay - wrapper page listing third-party embed platforms
// =====================================================================================

object VersePlayResolver {
    // movie embeds live on the first host, tv on the second; the player JS
    // treats them as primary/backup of the same backend
    private val HOSTS = listOf(
        "https://cineverse.modiplay.xyz",
        "https://rozgarlelo.modiplay.xyz"
    )

    class PlatformButton(
        val platform: String,   // vsembed | filesunny | todayfiles | hdplay4u | streamhg | vidara
        val code: String,       // per-title code, or an imdb:movie:0:0 style key for hdplay4u
        val url: String         // absolute embed url (proxy.php paths are on the wrapper host)
    )

    fun embedUrl(type: String, tmdbId: Int, season: Int, episode: Int): String {
        val base = HOSTS[if (type == "tv") 1 else 0]
        return if (type == "tv") {
            "$base/embed/tmdb/tv?id=$tmdbId&s=$season&e=$episode"
        } else {
            "$base/embed/tmdb/movie?id=$tmdbId"
        }
    }

    /** Backup host variant, used when the primary host refuses to answer. */
    fun altEmbedUrl(type: String, tmdbId: Int, season: Int, episode: Int): String {
        val base = HOSTS[if (type == "tv") 0 else 1]
        return if (type == "tv") {
            "$base/embed/tmdb/tv?id=$tmdbId&s=$season&e=$episode"
        } else {
            "$base/embed/tmdb/movie?id=$tmdbId"
        }
    }

    /**
     * Fetch the wrapper page and read its server buttons:
     *   <div class="srv-item" data-platform="vsembed" data-code="ixbbc"
     *        data-url="https://vsembed.com/ixbbc" onclick="selectServer(this)">
     */
    suspend fun platforms(type: String, tmdbId: Int, season: Int, episode: Int): List<PlatformButton> {
        val urls = listOf(embedUrl(type, tmdbId, season, episode), altEmbedUrl(type, tmdbId, season, episode))
        for (url in urls) {
            val html = runCatching { app.get(url).text }.getOrNull() ?: continue
            val buttons = Regex("<div\\s+class=\"srv-item[^\"]*\"[^>]*>", RegexOption.DOT_MATCHES_ALL)
                .findAll(html)
                .mapNotNull { btn ->
                    val attrs = Regex("data-([a-z]+)=\"([^\"]*)\"").findAll(btn.value)
                        .associate { it.groupValues[1] to it.groupValues[2] }
                    val platform = attrs["platform"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val code = attrs["code"]?.takeIf { it.isNotBlank() } ?: ""
                    val dataUrl = attrs["url"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val absolute = if (dataUrl.startsWith("http")) {
                        dataUrl
                    } else {
                        url.substringBefore("/") + "//" + url.substringAfter("//").substringBefore("/") + dataUrl
                    }
                    // html entities sneak into the proxy urls
                    PlatformButton(platform, code, absolute
                        .replace("&amp;", "&"))
                }
                .toList()
            if (buttons.isNotEmpty()) return buttons
        }
        return emptyList()
    }

    /**
     * The StreamHG hosts rotate and 401 direct hits; the wrapper's own proxy
     * page names the live mirror inside its embed iframe:
     *   <iframe id="emb" src="https://hanerix.com/e/{code}">
     */
    suspend fun streamHgMirror(code: String, type: String, tmdbId: Int, season: Int, episode: Int): String? {
        val urls = listOf(embedUrl(type, tmdbId, season, episode), altEmbedUrl(type, tmdbId, season, episode))
        for (base in urls) {
            val proxyUrl = "$base/proxy.php?p=streamhg&c=$code&noredirect=1"
            val html = runCatching { app.get(proxyUrl).text }.getOrNull() ?: continue
            val mirror = Regex("<iframe[^>]+src=\"(https?://[^\"]+/e/[^\"]+)\"").find(html)?.groupValues?.get(1)
            if (mirror != null) return mirror
        }
        return null
    }
}

// =====================================================================================
// Vidly - Next.js player with a session token
// =====================================================================================

object VidlyResolver {
    private const val MAIN = "https://vidly.pro"

    // keystream seed of the sealed api payload (from the player bundle)
    private const val PAYLOAD_SEED = "vY7#qL2!mZ9@wK4$"

    fun embedUrl(type: String, tmdbId: Int, season: Int, episode: Int): String =
        if (type == "tv") "$MAIN/tv/$tmdbId/$season/$episode" else "$MAIN/movie/$tmdbId"

    /** Session token baked into the server-rendered page (RSC flight data). */
    suspend fun sessionToken(type: String, tmdbId: Int, season: Int, episode: Int): String? {
        val html = runCatching {
            app.get(
                embedUrl(type, tmdbId, season, episode),
                headers = mapOf("User-Agent" to VidriftResolver.BROWSER_UA, "Referer" to "https://flixhub.us/")
            ).text
        }.getOrNull() ?: return null
        // the flight payload carries the player props, e.g. "token":"xxxx.yyyy"
        return Regex("token\\\\?\":\\\\?\"([A-Za-z0-9._-]{20,})").find(html)?.groupValues?.get(1)
    }

    /**
     * /api/sources answers with "v1.<base64url>" sealed text:
     * bytes 0..12 header, the rest XORed with a keystream seeded from
     * PAYLOAD_SEED and the response bytes themselves, then JSON.
     */
    fun decodePayload(sealed: String): String? {
        if (!sealed.startsWith("v1.")) return null
        val b64 = sealed.removePrefix("v1.").replace('-', '+').replace('_', '/')
        val data = try {
            android.util.Base64.decode(
                if (b64.length % 4 == 0) b64 else b64 + "====".substring(b64.length % 4),
                android.util.Base64.DEFAULT
            )
        } catch (_: Exception) {
            return null
        } ?: return null
        if (data.size <= 12) return null
        val header = data.copyOfRange(0, 12)
        val payload = data.copyOfRange(12, data.size)

        // four dwords: seed -> mix every seed char -> mix every byte of the full response
        fun dword(n: Int): Int {
            var s = 0x811c9dc5.toInt() xor (0x9e3779b9L * n).toInt()
            for (c in PAYLOAD_SEED) s = (s xor c.code) * 0x1000193
            for (b in data) s = (s xor (b.toInt() and 0xff)) * 0x1000193
            return s
        }
        val d0 = dword(0); val d1 = dword(1); val d2 = dword(2); val d3 = dword(3)

        var n = d0; var s = d1; var l = d2; var a = d3
        var r = 0
        val out = ByteArray(payload.size)
        for (i in payload.indices) {
            if (i and 3 == 0) {
                val e = n + s
                n = s xor (s ushr 9)
                s = l + (l shl 3)
                l = (l shl 21 or (l ushr 11)) + (e + ++a)
                r = e
            }
            out[i] = (payload[i].toInt() xor ((r ushr ((i and 3) * 8)) and 0xff)).toByte()
        }
        return try { String(out, Charsets.UTF_8) } catch (_: Exception) { null }
    }

    class VidlyLink(val label: String, val url: String, val quality: String?, val type: String?)

    /**
     * All servers Vidly offers for this title. The provider page hands out a
     * session token; /api/sources returns every server in one sealed blob.
     * NOTE: the api sits behind an aggressive firewall rule that rejects
     * datacenter addresses - from home connections it answers normally.
     */
    suspend fun links(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        imdbId: String?
    ): List<VidlyLink> {
        val token = sessionToken(type, tmdbId, season, episode) ?: return emptyList()
        val kind = if (type == "tv") "tv" else "movie"
        var query = "kind=$kind&provider=&t=${java.net.URLEncoder.encode(token, "UTF-8")}"
        if (type == "tv") query += "&tmdb=$tmdbId&s=$season&e=$episode"
        if (!imdbId.isNullOrBlank()) query += "&imdb=$imdbId"
        if (type != "tv") query += "&tmdb=$tmdbId"

        val res = runCatching {
            app.get(
                "$MAIN/api/sources?$query",
                headers = mapOf(
                    "User-Agent" to VidriftResolver.BROWSER_UA,
                    "Accept" to "*/*",
                    "Referer" to embedUrl(type, tmdbId, season, episode),
                    "Sec-Fetch-Dest" to "empty",
                    "Sec-Fetch-Mode" to "cors",
                    "Sec-Fetch-Site" to "same-origin"
                )
            )
        }.getOrNull() ?: return emptyList()
        val json = decodePayload(res.text) ?: return emptyList()

        // walk the sealed state for every object that carries a playable url
        val links = mutableListOf<VidlyLink>()
        fun walk(node: Any?, parentHint: String?) {
            when (node) {
                is JSONObject -> {
                    val label = listOf("name", "label", "title", "server", "provider", "source")
                        .firstNotNullOfOrNull { node.optString(it, "").takeIf { it.isNotBlank() && it != "null" } }
                    val url = listOf("file", "url", "src", "link")
                        .firstNotNullOfOrNull { node.optString(it, "").takeIf { it.startsWith("http") } }
                    val quality = node.optString("quality", "").takeIf { it.isNotBlank() && it != "null" }
                    val linkType = node.optString("type", "").takeIf { it.isNotBlank() && it != "null" }
                    if (url != null) {
                        val serverTag = node.optString("source", "").takeIf { it.isNotBlank() && it != "null" }
                        links.add(
                            VidlyLink(
                                label = listOfNotNull(serverTag, label, parentHint).distinct().joinToString(" "),
                                url = url,
                                quality = quality,
                                type = linkType
                            )
                        )
                    }
                    for (key in node.keys()) walk(node.get(key), label ?: parentHint)
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.get(i), parentHint)
            }
        }
        runCatching { walk(JSONObject(json), null) }
        return links.distinctBy { it.url }
    }
}
