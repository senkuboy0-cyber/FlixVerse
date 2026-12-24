package com.flixhub

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import org.json.JSONArray
import org.json.JSONObject

/**
 * The "Rift" server on flixhub.us: the same embed.vidrift.net player used by
 * many sites, reached with parent=flixhub.us.
 *
 * 4-step chain from a TMDB id to playable links, mirroring what the flixhub.us
 * watch page does inside its embed.vidrift.net iframe:
 *
 * 1. GET embed.vidrift.net/embed/{movie/{id} | tv/{id}/{season}/{episode}}
 *    The page is server-side rendered and carries two inline scripts:
 *      var subtitleTracks = [...];            // /api/subtitles/... VTT urls, all languages
 *      var embedMeta = {...};                 // playbackToken, bigbangUrl, provider hints, off list
 * 2. BigBang needs no API call: bigbangUrl / bigbangFallback are direct HLS manifests.
 * 3. Every other provider comes from
 *      GET /api/source/{movie|tv path}?token={playbackToken}&provider={name}&parent=flixhub.us
 *    which answers { success, source, maxRes, streams: [{name, url, proxyUrl, type, provider}], subtitles: [] }.
 *    Each stream is one language variant ("Tamil", "Hindi", "Multi-audio", ...).
 *    The player's rule is url = s.url || s.proxyUrl (proxy urls also start with / or e1.saltmeadow.link).
 * 4. The embed page AND the /api endpoints sit behind the Cloudflare WAF:
 *    both only answer to the full browser header set (sec-ch-ua, sec-fetch,
 *    ...) - User-Agent + Referer alone get a 403 block page (verified live).
 *    The /api endpoints additionally only speak HTTP/2, which OkHttp does.
 */
object VidriftResolver {
    const val EMBED = "https://embed.vidrift.net"
    private const val PARENT = "flixhub.us"

    // One browser identity everywhere: page, api, and the CDN requests the
    // player makes - the CDNs 403/404 anything that does not look like this.
    const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // Header shape that the WAF in front of /api/* accepts (verified from a real session)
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
        val name: String?,      // language variant: "Tamil", "Hindi", "Multi-audio", "Orion · Hindi", ...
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

    // ---------------- Step 3: the provider cascade ----------------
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

    // ---------------- Step 3b: /api/source ----------------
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
