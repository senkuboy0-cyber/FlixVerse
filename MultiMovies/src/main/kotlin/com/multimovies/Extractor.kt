package com.multimovies

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ─────────────────────────────────────────────────────────────
// Shared helpers
// ─────────────────────────────────────────────────────────────

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** scheme + host of a url, or null when unparseable */
private fun urlOrigin(url: String): String? = try {
    val u = URI(url)
    if (u.scheme == null || u.host == null) null else "${u.scheme}://${u.host}"
} catch (_: Exception) {
    null
}

/** last path segment of a url, query stripped */
private fun lastSegment(url: String): String =
    url.substringBefore("#").substringBefore("?").trimEnd('/').substringAfterLast('/')

/**
 * Process-wide url dedupe. The same platform link can be reached through
 * several of the site's server buttons at once (the hub page and the mirror
 * page both hand out the same file hosts), so per-call sets are not enough.
 */
private object LinkDedupe {
    private val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

    fun isNew(url: String): Boolean = seenUrls.add(url)
}

private suspend fun emitLink(
    source: String,
    label: String,
    url: String,
    type: ExtractorLinkType,
    quality: Int? = null,
    referer: String? = null,
    headers: Map<String, String> = emptyMap(),
    localSeen: MutableSet<String>,
    callback: (ExtractorLink) -> Unit
) {
    if (!url.startsWith("http")) return
    if (!localSeen.add(url)) return
    if (!LinkDedupe.isNew(url)) return
    callback(
        newExtractorLink(source, label, url, type) {
            this.quality = quality ?: Qualities.Unknown.value
            if (referer != null) this.referer = referer
            if (headers.isNotEmpty()) this.headers = headers
        }
    )
}

private suspend fun pushSub(
    label: String?,
    url: String?,
    headers: Map<String, String> = emptyMap(),
    seen: MutableSet<String>,
    subtitleCallback: (SubtitleFile) -> Unit
) {
    if (url.isNullOrBlank() || !url.startsWith("http")) return
    if (!seen.add(url)) return
    runCatching {
        subtitleCallback(
            newSubtitleFile(label?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtitles", url) {
                if (headers.isNotEmpty()) this.headers = headers
            }
        )
    }
}

// ─────────────────────────────────────────────────────────────
// Vidrift  (embed.vidrift.net/embed/movie/{id} | /embed/tv/{id}/{s}/{e})
//
// The embed page is server rendered and carries two inline scripts:
//   var subtitleTracks = [...];  var embedMeta = {...};
// embedMeta holds the playbackToken, the direct bigbang manifests and the
// provider hints. Every other provider answers
//   GET /api/source/{movie|tv path}?token=&provider=&parent=
// with { streams: [{name, url, proxyUrl, provider, type}], subtitles: [] }.
// The page and the api both sit behind a WAF that wants the full browser
// header set (sec-ch-ua, sec-fetch, ...) and HTTP/2.
// ─────────────────────────────────────────────────────────────

class Vidrift : ExtractorApi() {
    override var name = "Vidrift"
    override var mainUrl = "https://embed.vidrift.net"
    override val requiresReferer = false

    private val parent = "m1.multimovies.living"

    private val xhrHeaders = mapOf(
        "User-Agent" to DESKTOP_UA,
        "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin"
    )

    private val docHeaders = mapOf(
        "User-Agent" to DESKTOP_UA,
        "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "https://$parent/",
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "cross-site",
        "Upgrade-Insecure-Requests" to "1"
    )

    private val serverLabels = mapOf(
        "bigbang" to "BigBang", "polaris" to "Polaris", "vexon" to "Vexon", "evion" to "Evion",
        "orion" to "Orion", "prime" to "Prime", "turbo" to "Turbo", "selfhost" to "Direct",
        "cine" to "Cine", "comet" to "Comet", "atlas" to "Atlas", "anime" to "Anime",
        "animedub" to "Anime Dub", "titan" to "Titan", "lyra" to "Lyra", "vela" to "Vela",
        "iarch" to "Hindi"
    )

    private fun serverName(fromResponse: String?, fromStream: String?): String {
        val raw = (fromStream ?: fromResponse)?.trim()?.takeIf { it.isNotBlank() } ?: return "Server"
        return serverLabels[raw.lowercase()] ?: raw.replaceFirstChar { it.uppercase() }
    }

    /** relative urls (subtitles, same-origin proxies) live on the embed host */
    private fun absolutize(url: String?): String? = when {
        url.isNullOrBlank() -> null
        url.startsWith("http") -> url
        url.startsWith("/") -> mainUrl + url
        else -> null
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val path = Regex("""/embed/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
            .find(url)?.groupValues ?: return
        val type = path[1]
        val tmdbId = path[2]
        val season = path.getOrNull(3)?.toIntOrNull() ?: 1
        val episode = path.getOrNull(4)?.toIntOrNull() ?: 1
        val embedPath = if (type == "tv") "tv/$tmdbId/$season/$episode" else "movie/$tmdbId"

        var page = runCatching { app.get(url, headers = docHeaders) }.getOrNull()
        if (page != null && (page.text.contains("Just a moment") || page.text.contains("challenge-platform"))) {
            runCatching { page = app.get(url, headers = docHeaders, interceptor = CloudflareKiller()) }.getOrNull()
        }
        val html = page?.text ?: return

        val m = Regex(
            "var\\s+subtitleTracks\\s*=\\s*(\\[.*?\\]);\\s*var\\s+embedMeta\\s*=\\s*(\\{.*?\\});\\s*</script>",
            RegexOption.DOT_MATCHES_ALL
        ).find(html) ?: return
        val meta = runCatching { JSONObject(m.groupValues[2]) }.getOrNull() ?: return

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        val subHeaders = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$mainUrl/")

        fun JSONObject.str(key: String): String? =
            optString(key, "").takeIf { it.isNotBlank() && it != "null" }

        // 1) subtitles baked into the embed page
        runCatching { JSONArray(m.groupValues[1]) }.getOrNull()?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                pushSub(
                    o.str("label") ?: o.str("lang") ?: o.str("code"),
                    absolutize(o.str("url")),
                    subHeaders, seenSubs, subtitleCallback
                )
            }
        }
        meta.optJSONArray("bigbangSubtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                pushSub(
                    o.str("label") ?: o.str("lang") ?: o.str("code"),
                    absolutize(o.str("url")),
                    subHeaders, seenSubs, subtitleCallback
                )
            }
        }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

        // 2) bigbang manifests ship with the page itself
        listOfNotNull(meta.str("bigbangUrl"), meta.str("bigbangFallback"), meta.str("bigbangLast"))
            .forEach { big ->
                emitLink(
                    "Vidrift", "Vidrift · BigBang", big, ExtractorLinkType.M3U8,
                    referer = mainUrl, headers = mapOf("User-Agent" to DESKTOP_UA),
                    localSeen = seenUrls, callback = callback
                )
            }

        // 3) provider cascade through /api/source
        val off = ArrayList<String>()
        meta.optJSONArray("off")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i)?.takeIf { it.isNotBlank() }?.let { off.add(it) }
        }
        val providers = mutableListOf("orion", "vela", "titan", "atlas", "lyra", "iarch")
        if (!meta.str("evionUrl").isNullOrBlank()) providers.add("evion")
        if (!meta.str("vexonUrl").isNullOrBlank()) providers.add("vexon")
        if (!meta.str("selfhostUrl").isNullOrBlank()) providers.add("selfhost")
        meta.str("provider")?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() && it.matches(Regex("[a-z0-9_-]+")) }
            ?.let { hinted ->
                providers.remove(hinted)
                providers.add(0, hinted)
            }
        val token = meta.str("playbackToken")

        providers.filter { it !in off || it == meta.str("provider") }.amap { provider ->
            runCatching {
                if (token.isNullOrBlank()) return@runCatching
                val api = "$mainUrl/api/source/$embedPath" +
                    "?token=${java.net.URLEncoder.encode(token, "UTF-8")}" +
                    "&provider=$provider&parent=$parent"
                val res = app.get(
                    api,
                    headers = xhrHeaders + mapOf("Origin" to mainUrl, "Referer" to url)
                )
                val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return@runCatching
                if (!obj.optBoolean("success", false)) return@runCatching

                obj.optJSONArray("subtitles")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        pushSub(
                            o.str("label") ?: o.str("lang") ?: o.str("code"),
                            absolutize(o.str("url")),
                            subHeaders, seenSubs, subtitleCallback
                        )
                    }
                }

                val qualityName = obj.optInt("maxRes", 0).takeIf { it > 0 }?.let { "${it}p" }
                val streams = obj.optJSONArray("streams") ?: return@runCatching
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val streamUrl = s.str("url")?.let { absolutize(it) }
                        ?: s.str("proxyUrl")?.let { absolutize(it) }
                        ?: continue
                    val server = serverName(obj.str("source") ?: provider, s.str("provider"))
                    val language = s.str("name")?.replace(Regex("^[^·]+·\\s*"), "")
                    val label = when {
                        !language.isNullOrBlank() -> "Vidrift · $server $language"
                        else -> "Vidrift · $server"
                    }
                    emitLink(
                        "Vidrift", label, streamUrl,
                        if (s.str("type") == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                        quality = qualityName?.let { getQualityFromName(it) },
                        referer = mainUrl,
                        headers = mapOf("User-Agent" to DESKTOP_UA),
                        localSeen = seenUrls, callback = callback
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vidbolt  (vidbolt.xyz/{movie|tv}/{id}[/s/e])
//
// The embed page carries window.__vbTok and the api answers
//   GET /api/resolve?type=&id=&hevc=0[&season=&episode=]
// with { stream: { server, sources: [{url, kind, quality, language}],
//                subtitles: [{label, url}] } }. The urls are signed and
// play without any referer.
// ─────────────────────────────────────────────────────────────

class Vidbolt : ExtractorApi() {
    override var name = "Vidbolt"
    override var mainUrl = "vidbolt" // matches vidbolt.xyz / vidbolt.st
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val parts = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
            .find(url.substringBefore("?"))?.groupValues ?: return
        val type = parts[1]
        val id = parts[2]

        val embedHtml = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "https://m1.multimovies.living/",
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site"
                )
            ).text
        }.getOrNull() ?: return
        val tok = Regex("""window\.__vbTok\s*=\s*"([^"]+)"""").find(embedHtml)?.groupValues?.get(1)
            ?: return

        val api = "$origin/api/resolve?type=$type&id=$id&hevc=0" +
            if (type == "tv") "&season=${parts.getOrNull(3)}&episode=${parts.getOrNull(4)}" else ""
        val res = runCatching {
            app.get(
                api,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Accept" to "application/json, text/plain, */*",
                    "Referer" to url.substringBefore("?"),
                    "x-vb-token" to tok,
                    "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
                    "sec-ch-ua-mobile" to "?0",
                    "sec-ch-ua-platform" to "\"Windows\"",
                    "Sec-Fetch-Dest" to "empty",
                    "Sec-Fetch-Mode" to "cors",
                    "Sec-Fetch-Site" to "same-origin"
                )
            ).text
        }.getOrNull() ?: return
        val obj = runCatching { JSONObject(res) }.getOrNull() ?: return
        val stream = obj.optJSONObject("stream") ?: return

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        stream.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                pushSub(
                    s.optString("label").takeIf { it.isNotBlank() },
                    s.optString("url").takeIf { it.isNotBlank() },
                    seen = seenSubs, subtitleCallback = subtitleCallback
                )
            }
        }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        val sources = stream.optJSONArray("sources") ?: return
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val link = s.optString("url").takeIf { it.startsWith("http") } ?: continue
            val quality = s.optString("quality").takeIf { it.isNotBlank() }
            val language = s.optString("language").takeIf { it.isNotBlank() }
            val label = buildString {
                append("Vidbolt")
                if (!language.isNullOrBlank()) append(" · $language")
                if (!quality.isNullOrBlank()) append(" · $quality")
            }
            emitLink(
                "Vidbolt", label, link,
                if (s.optString("kind") == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                quality = quality?.let { getQualityFromName(it) },
                localSeen = seenUrls, callback = callback
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────
// VidOut  (vidout.pages.dev/movie/{id} | /tv/{id}/s{n}/e{n})
//
// The player reads its streams from a github api repo:
//   movie:  {GH}/hls/movie/{tmdbId}                       (plain text url)
//   tv:     {GH}/hls/tv/{tmdbId}/S{n}.json                ({"<episode>": url})
// /hls3/ urls get the rotating CDN origin from {GH}/evdomain.txt.
// Movie paths can carry an imdb id, which resolves to tmdb through the
// same find proxy the player uses.
// ─────────────────────────────────────────────────────────────

class VidOut : ExtractorApi() {
    override var name = "VidOut"
    override var mainUrl = "vidout.pages.dev"
    override val requiresReferer = false

    private val GH = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main"
    private val FIND = "https://db.wecollege.net/3"

    private val langNames = mapOf(
        "en" to "English", "hi" to "Hindi", "bn" to "Bengali", "ta" to "Tamil", "te" to "Telugu",
        "ml" to "Malayalam", "kn" to "Kannada", "mr" to "Marathi", "pa" to "Punjabi", "ur" to "Urdu",
        "ar" to "Arabic", "de" to "German", "es" to "Spanish", "fr" to "French", "id" to "Indonesian",
        "it" to "Italian", "ja" to "Japanese", "ko" to "Korean", "ms" to "Malay", "nl" to "Dutch",
        "pt" to "Portuguese", "ru" to "Russian", "th" to "Thai", "tr" to "Turkish", "vi" to "Vietnamese",
        "zh" to "Chinese", "fa" to "Persian", "pl" to "Polish", "he" to "Hebrew"
    )

    @Volatile private var evDomainCache: String? = null
    @Volatile private var evDomainAt: Long = 0

    private suspend fun evDomain(): String? {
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

    private suspend fun applyEvDomain(url: String): String {
        if (!url.contains("/hls3/")) return url
        val domain = evDomain() ?: return url
        return Regex("^https?://[^/]+").replace(url, domain)
    }

    /** imdb id -> tmdb id through the find api the player itself uses */
    private suspend fun resolveTmdb(id: String, type: String): String? {
        if (!id.startsWith("tt")) return id
        return runCatching {
            val obj = JSONObject(app.get("$FIND/find/$id?external_source=imdb_id").text)
            val key = if (type == "tv") "tv_results" else "movie_results"
            val arr = obj.optJSONArray(key) ?: return@runCatching null
            val first = arr.optJSONObject(0) ?: return@runCatching null
            first.optInt("id", 0).takeIf { it > 0 }?.toString()
        }.getOrNull() ?: id
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val parts = Regex("""/(movie|tv)/(tt\d+|\d+)(?:/(?:s)?(\d+)(?:/(?:e)?(\d+))?)?""", RegexOption.IGNORE_CASE)
            .find(url.substringBefore("?"))?.groupValues ?: return
        val type = parts[1].lowercase()
        val rawId = parts[2]
        val season = parts.getOrNull(3)?.toIntOrNull() ?: 1
        val episode = parts.getOrNull(4)?.toIntOrNull() ?: 1

        val tmdbId = resolveTmdb(rawId, type) ?: return
        val streamUrl = runCatching {
            if (type == "tv") {
                val body = app.get("$GH/hls/tv/$tmdbId/S$season.json").text
                JSONObject(body).optString(episode.toString(), "").takeIf { it.startsWith("http") }
            } else {
                app.get("$GH/hls/movie/$tmdbId").text.trim().takeIf { it.startsWith("http") }
            }
        }.getOrNull() ?: return

        val finalUrl = applyEvDomain(streamUrl)
        val qualityName = Regex("""(\d{3,4})p""").find(finalUrl)?.groupValues?.get(1)?.let { "${it}p" }
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        emitLink(
            "VidOut", "VidOut", finalUrl, ExtractorLinkType.M3U8,
            quality = qualityName?.let { getQualityFromName(it) },
            localSeen = seenUrls, callback = callback
        )

        // subtitles baked into the api repo
        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        suspend fun subUrl(path: String) = runCatching { app.get(path).text }.getOrNull()
        if (type == "tv") {
            runCatching {
                val obj = JSONObject(subUrl("$GH/sub/tv/$tmdbId/$season/$episode/subtitles.json") ?: return@runCatching)
                val subs = obj.optJSONObject("subtitles") ?: return@runCatching
                for (key in subs.keys()) {
                    pushSub(
                        langNames[key] ?: key.uppercase(),
                        subs.optString(key, ""),
                        seen = seenSubs, subtitleCallback = subtitleCallback
                    )
                }
            }
            runCatching {
                val obj = JSONObject(subUrl("$GH/sub/tv/$tmdbId/$season/endpoints.json") ?: return@runCatching)
                for (key in obj.keys()) {
                    val stem = obj.optString(key, "")
                    if (stem.startsWith("http")) {
                        pushSub(
                            langNames[key] ?: key.uppercase(), "${stem}${key}.srt",
                            seen = seenSubs, subtitleCallback = subtitleCallback
                        )
                    }
                }
            }
        } else {
            runCatching {
                val obj = JSONObject(subUrl("$GH/sub/movie/$tmdbId/subtitles.json") ?: return@runCatching)
                val subs = obj.optJSONObject("subtitles") ?: return@runCatching
                for (key in subs.keys()) {
                    pushSub(
                        langNames[key] ?: key.uppercase(),
                        subs.optString(key, ""),
                        seen = seenSubs, subtitleCallback = subtitleCallback
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// CineVerse  (rozgarlelo.modiplay.xyz / cineverse.modiplay.xyz)
//
// A wrapper page that lists the actual embed hosts as buttons:
//   <div class="srv-item" data-platform="vsembed" data-code="ixbbc"
//        data-url="https://vsembed.com/ixbbc" data-pname="VidShared">
// Platforms:
//   vsembed / filesunny / todayfiles / vidara -> direct data-url
//   streamhg -> rotating mirror, the wrapper's proxy.php names the live host
//   hdplay4u -> /proxy.php?...&c={tt...:movie:0:0|tt...:tv:s:e} key form
// ─────────────────────────────────────────────────────────────

open class CineVerse : ExtractorApi() {
    override var name = "CineVerse"
    override var mainUrl = "https://rozgarlelo.modiplay.xyz"
    override val requiresReferer = false

    /** live streamhg mirror from the wrapper's own proxy page */
    private suspend fun streamHgMirror(origin: String, code: String): String? {
        val html = runCatching {
            app.get("$origin/proxy.php?p=streamhg&c=$code&noredirect=1", headers = mapOf("User-Agent" to DESKTOP_UA)).text
        }.getOrNull() ?: return null
        return Regex("""<iframe[^>]+src="(https?://[^"]+/e/[^"]+)"""").find(html)?.groupValues?.get(1)
    }

    /** "tt27988879:movie:0:0" -> watch url; "tt0944947:tv:1:1" -> episode url */
    private fun hubUrl(key: String): String? {
        val decoded = runCatching { java.net.URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
        val parts = decoded.split(":")
        val id = parts.getOrNull(0)?.trim().orEmpty()
        if (id.isBlank()) return null
        return if (parts.getOrNull(1) == "tv") {
            val s = (parts.getOrNull(2)?.toIntOrNull() ?: 1).coerceAtLeast(1)
            val e = (parts.getOrNull(3)?.toIntOrNull() ?: 1).coerceAtLeast(1)
            "https://hdplay4u.net/series/$id/s-$s/ep-$e?embed=1"
        } else {
            "https://hdplay4u.net/watch/$id?embed=1"
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val html = runCatching {
            app.get(url, headers = mapOf("User-Agent" to DESKTOP_UA), referer = "https://m1.multimovies.living/").text
        }.getOrNull() ?: return

        val buttons = Regex("""<div\s+class="srv-item[^"]*"[^>]*>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .mapNotNull { btn ->
                val attrs = Regex("""data-([a-z]+)="([^"]*)"""").findAll(btn.value)
                    .associate { it.groupValues[1] to it.groupValues[2] }
                val platform = attrs["platform"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val code = attrs["code"].orEmpty()
                val dataUrl = attrs["url"].orEmpty().replace("&amp;", "&")
                Triple(platform, code, dataUrl)
            }
            .toList()
        if (buttons.isEmpty()) return

        // every server resolves at once - each one walks its own chain
        buttons.amap { (platform, code, dataUrl) ->
            runCatching {
                when (platform) {
                    "streamhg" -> {
                        val mirror = streamHgMirror(origin, code)
                            ?: dataUrl.takeIf { it.startsWith("http") }
                        if (mirror != null) loadExtractor(mirror, url, subtitleCallback, callback)
                    }
                    "hdplay4u" -> {
                        val key = Regex("""[?&]c=([^&"]+)""").find(dataUrl)?.groupValues?.get(1)
                            ?: code.takeIf { it.contains(":") }
                        val watch = key?.let { hubUrl(it) }
                            ?: dataUrl.takeIf { it.startsWith("http") }
                        if (watch != null) loadExtractor(watch, url, subtitleCallback, callback)
                    }
                    else -> {
                        val absolute = when {
                            dataUrl.startsWith("http") -> dataUrl
                            dataUrl.startsWith("/") -> origin + dataUrl
                            else -> null
                        }
                        if (absolute != null) loadExtractor(absolute, url, subtitleCallback, callback)
                    }
                }
            }
        }
    }
}

/** The same wrapper on its second host (the two are primary/backup of one backend). */
class CineVerseAlt : CineVerse() {
    override var mainUrl = "https://cineverse.modiplay.xyz"
}

// ─────────────────────────────────────────────────────────────
// Neozen  (streams.theneozen.com/embed/...)
//
// The embed page reads its id from inline vars:
//   let FinalID = "255483"; let idType = "tmdbid"; let myKey = "...";
//   let season = "1"; let epname = "1";
//   let player_base = "https://stm.theneozen.com"; let api_url = "https://streams.theneozen.com";
// 1. GET {api_url}/myseriesapi?{idType}={FinalID}&season&epname&key   (tv)
//    GET {api_url}/mymovieapi?{idType}={FinalID}&key                 (movie)
//    with the embed page as referer -> data: [{filename, fileslug, fsize}]
// 2. POST https://pro.theneozen.com/embedhelper2.php (sid=<fileslug>) ->
//    { sources: {platform: {siteUrl, friendlyName}}, mresult: b64{platform: code} }
// 3. every platform becomes {siteUrl}{code} and hands over to loadExtractor.
// When the api has no data the page falls back to a static embed list.
// ─────────────────────────────────────────────────────────────

class Neozen : ExtractorApi() {
    override var name = "Neozen"
    override var mainUrl = "streams.theneozen.com"
    override val requiresReferer = false

    private val HELPER = "https://pro.theneozen.com/embedhelper2.php"

    private fun JSONObject.str(key: String): String? =
        optString(key, "").takeIf { it.isNotBlank() && it != "null" }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = runCatching {
            app.get(url, headers = mapOf("User-Agent" to DESKTOP_UA), referer = "https://m1.multimovies.living/").text
        }.getOrNull() ?: return

        fun letVar(name: String): String? =
            Regex("""let\s+$name\s*=\s*"([^"]*)"""").find(html)?.groupValues?.get(1)

        val finalId = letVar("FinalID") ?: return
        val idType = letVar("idType") ?: return
        val myKey = letVar("myKey") ?: return
        val season = letVar("season") ?: "1"
        val epname = letVar("epname") ?: "1"
        val apiUrl = letVar("api_url") ?: "https://streams.theneozen.com"
        val isSeries = url.substringBefore("?").contains("/embed/tv/")

        val api = if (isSeries) {
            "$apiUrl/myseriesapi?$idType=$finalId&season=$season&epname=$epname&key=$myKey"
        } else {
            "$apiUrl/mymovieapi?$idType=$finalId&key=$myKey"
        }
        val apiBody = runCatching { app.get(api, headers = mapOf("User-Agent" to DESKTOP_UA), referer = url).text }
            .getOrNull()
        val entries = runCatching {
            JSONObject(apiBody).optJSONArray("data")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            }
        }.getOrNull().orEmpty()

        if (entries.isEmpty()) {
            // static fallback embeds of the page, keyed by id type
            fallbackEmbeds(html, idType, finalId, season, epname).amap { embed ->
                runCatching { loadExtractor(embed, url, subtitleCallback, callback) }
            }
            return
        }

        // every file entry resolves at once - each one walks its own chain
        entries.mapNotNull { entry ->
            entry.optString("fileslug").takeIf { it.isNotBlank() }
        }.amap { sid ->
            runCatching {
                val res = app.post(
                    HELPER,
                    headers = mapOf(
                        "User-Agent" to DESKTOP_UA,
                        "Origin" to "https://stm.theneozen.com",
                        "Referer" to "https://stm.theneozen.com/embed/$sid"
                    ),
                    data = mapOf(
                        "sid" to sid,
                        "UserFavSite" to "",
                        "currentDomain" to """["stm.theneozen.com"]"""
                    )
                )
                val obj = JSONObject(res.text)
                val codes = runCatching {
                    JSONObject(
                        String(Base64.decode(obj.optString("mresult"), Base64.DEFAULT), Charsets.UTF_8)
                    )
                }.getOrNull() ?: return@runCatching

                val sources = obj.optJSONObject("sources") ?: return@runCatching
                for (key in codes.keys()) {
                    val siteUrl = sources.optJSONObject(key)?.str("siteUrl") ?: continue
                    val code = codes.optString(key, "").takeIf { it.isNotBlank() } ?: continue
                    loadExtractor(
                        siteUrl.trimEnd('/') + "/" + code.trimStart('/'),
                        url, subtitleCallback, callback
                    )
                }
            }
        }
    }

    /**
     * The page's own fallback list:
     *   let fallbackLinks = idType === "imdbid" ? [ ...imdb list... ] : [ ...tmdb list... ];
     */
    private fun fallbackEmbeds(
        html: String,
        idType: String,
        finalId: String,
        season: String,
        epname: String
    ): List<String> {
        val start = html.indexOf("let fallbackLinks")
        if (start < 0) return emptyList()
        val end = html.indexOf("];", start)
        if (end < 0) return emptyList()
        val block = html.substring(start, end + 1)
        val split = block.indexOf("] : [")
        val list = if (split >= 0) {
            if (idType == "imdbid") block.substring(0, split) else block.substring(split + 4)
        } else block

        return Regex("""name:\s*"[^"]+",\s*link:\s*`([^`]+)`""")
            .findAll(list)
            .map { it.groupValues[1] }
            .map { template ->
                template
                    .replace("\${FinalID}", finalId)
                    .replace("\${season}", season)
                    .replace("\${epname}", epname)
                    .replace("\${encodeURIComponent(epname)}", java.net.URLEncoder.encode(epname, "UTF-8"))
            }
            .filter { it.startsWith("http") }
            .toList()
    }
}

// ─────────────────────────────────────────────────────────────
// HubPlay  (hdplay4u.net/watch/{imdb} | /series/{key}/s-{n}/ep-{n})
//
// Every watch page embeds window.__PA_PLAY__ where the playable urls hide
// in a sealed object k = { v, s, c, m, b }:
//  1. find the nonce whose SHA-256(salt + nonce) equals the 8 words of c
//     (client side proof of work, m is the search limit)
//  2. key = SHA-256(salt + ":" + nonce + ":" + SECRET)
//  3. blob = XOR of 32 byte blocks with SHA-256(key + bigEndian32(index))
//     -> a json array of [path, value] patches
//  4. patched values with the "pa!~" prefix are base64url + repeating key XOR
// ─────────────────────────────────────────────────────────────

class HubPlay : ExtractorApi() {
    override var name = "HDPlay4u"
    override var mainUrl = "hdplay4u.net"
    override val requiresReferer = false

    private object Seal {
        private const val SECRET =
            "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"
        private const val SEAL_KEY = "pa4u-stream-seal-v1"
        private const val SEAL_PREFIX = "pa!~"

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun readIntBE(b: ByteArray, word: Int): Int =
            ((b[word * 4].toInt() and 0xFF) shl 24) or
                ((b[word * 4 + 1].toInt() and 0xFF) shl 16) or
                ((b[word * 4 + 2].toInt() and 0xFF) shl 8) or
                (b[word * 4 + 3].toInt() and 0xFF)

        /** Proof of work: SHA-256(salt + nonce) must equal the words of `check`. */
        fun findNonce(salt: String, check: String, maxNonce: Int): Int {
            val target = IntArray(8) { i ->
                java.lang.Long.parseLong(check.substring(i * 8, i * 8 + 8), 16).toInt()
            }
            val prefix = salt.toByteArray(Charsets.UTF_8)
            for (n in 0..maxNonce) {
                val digest = sha256(prefix + n.toString().toByteArray(Charsets.UTF_8))
                var ok = true
                for (i in 0 until 8) {
                    if (readIntBE(digest, i) != target[i]) {
                        ok = false
                        break
                    }
                }
                if (ok) return n
            }
            throw IllegalStateException("seal nonce not found")
        }

        /** Decrypt the blob into the json array of [path, value] patches. */
        fun decrypt(salt: String, nonce: Int, blob: String): JSONArray? {
            val key = sha256("${salt}:$nonce:$SECRET".toByteArray(Charsets.UTF_8))
            val data = try {
                Base64.decode(blob, Base64.DEFAULT)
            } catch (_: Exception) {
                return null
            }
            val out = ByteArray(data.size)
            val buf = ByteArray(key.size + 4)
            key.copyInto(buf, 0)
            var offset = 0
            var block = 0
            while (offset < data.size) {
                buf[key.size] = (block ushr 24).toByte()
                buf[key.size + 1] = (block ushr 16).toByte()
                buf[key.size + 2] = (block ushr 8).toByte()
                buf[key.size + 3] = block.toByte()
                val keystream = sha256(buf)
                val n = minOf(32, data.size - offset)
                for (j in 0 until n) {
                    out[offset + j] = (data[offset + j].toInt() xor keystream[j].toInt()).toByte()
                }
                offset += 32
                block++
            }
            return runCatching { JSONArray(String(out, Charsets.UTF_8)) }.getOrNull()
        }

        /** Remove the "pa!~" field seal: base64url then repeating-key XOR. */
        fun unseal(value: String?): String? {
            if (value == null || !value.startsWith(SEAL_PREFIX)) return value
            val clean = value.substring(SEAL_PREFIX.length)
                .replace('-', '+')
                .replace('_', '/')
            val padded = if (clean.length % 4 == 0) clean
            else clean + "====".substring(clean.length % 4)
            val raw = try {
                Base64.decode(padded, Base64.DEFAULT)
            } catch (_: Exception) {
                return null
            }
            val key = SEAL_KEY.toByteArray(Charsets.ISO_8859_1)
            val out = ByteArray(raw.size)
            for (i in raw.indices) {
                out[i] = (raw[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            return String(out, Charsets.ISO_8859_1)
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val watch = when {
            url.startsWith("http") -> url
            else -> {
                // key form: "tt27988879:movie:0:0" / "tt0944947:tv:1:1"
                val parts = url.split(":")
                val id = parts.getOrNull(0)?.trim().orEmpty()
                if (id.isBlank()) return
                if (parts.getOrNull(1) == "tv") {
                    val s = (parts.getOrNull(2)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                    val e = (parts.getOrNull(3)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                    "https://hdplay4u.net/series/$id/s-$s/ep-$e?embed=1"
                } else {
                    "https://hdplay4u.net/watch/$id?embed=1"
                }
            }
        }

        val html = runCatching {
            app.get(
                watch,
                headers = mapOf("User-Agent" to DESKTOP_UA),
                referer = referer ?: "https://m1.multimovies.living/"
            ).text
        }.getOrNull() ?: return

        val play = MultiMoviesJson.balancedObject(html, "window.__PA_PLAY__") ?: return
        val k = play.optJSONObject("k") ?: return
        val salt = k.optString("s").takeIf { it.isNotBlank() } ?: return
        val check = k.optString("c").takeIf { it.isNotBlank() } ?: return
        val maxNonce = k.optInt("m", 150000)
        val blob = k.optString("b").takeIf { it.isNotBlank() } ?: return

        val nonce = try {
            Seal.findNonce(salt, check, maxNonce)
        } catch (_: Exception) {
            return
        }
        val entries = Seal.decrypt(salt, nonce, blob) ?: return

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

        // every sealed stream variant, primary p.video_url first
        val variants = LinkedHashMap<String, Boolean>() // url -> isPrimary
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONArray(i) ?: continue
            if (entry.length() < 2) continue
            val path = entry.optJSONArray(0) ?: continue
            val raw = entry.optString(1, "").takeIf { it.isNotBlank() } ?: continue
            val value = Seal.unseal(raw) ?: continue
            if (!value.startsWith("http")) {
                // subtitle tracks ride along in the same patches
                if (value.substringBefore("?").endsWith(".vtt") || value.substringBefore("?").endsWith(".srt")) {
                    val leaf = if (path.length() > 0) path.optString(path.length() - 1) else ""
                    val label = leaf.takeIf { it.isNotBlank() && !it.equals("file", true) && !it.equals("url", true) }
                        ?: "Subtitles"
                    pushSub(label, value, seen = seenSubs, subtitleCallback = subtitleCallback)
                }
                continue
            }
            val leaf = if (path.length() > 0) path.optString(path.length() - 1) else ""
            val root = if (path.length() > 0) path.optString(0) else ""
            val isVideo = leaf == "video_url" || leaf == "m3u8_url" || leaf == "hls"
            if (!isVideo) continue
            variants[value] = root == "p" && leaf == "video_url"
        }

        variants.entries.sortedByDescending { it.value }.forEach { (link, primary) ->
            val label = if (primary) "HDPlay4u" else "HDPlay4u · Alt"
            val isM3u8 = link.contains(".m3u8", ignoreCase = true)
            emitLink(
                "HDPlay4u", label, link,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                referer = "https://hdplay4u.net/",
                headers = mapOf("User-Agent" to DESKTOP_UA),
                localSeen = seenUrls, callback = callback
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────
// VidShared family  (vsembed.com / filesunny-play.com / todayfiles-play.com)
//
// One player codebase behind three hosts. Two requests per video:
//  1. GET /api/stream?s={code}&ld=1 -> {data: {subtitles: [{lang, label, url}]}}
//  2. GET /api/stream/tracking?c={c}&ld=1&transport=body
//     c = AES-CBC(code) hex; the answer carries the sealed stream config in
//     the x-tracking header, decrypted with the same key/iv:
//     {stream: {hls, tiktok, tiktok_alt}}
// Key and iv come from fixed char tables; the iv mixes in the hostname.
// ─────────────────────────────────────────────────────────────

open class VidSharedBase : ExtractorApi() {
    override var name = "VidShared"
    override var mainUrl = "vsembed.com"
    override val requiresReferer = false

    private val keyHex = "1d54a1d53c1d56e1d6811d53c1d6831d"
    private val saltHex = "1f5101f5dd1f5111f6aa1f6e126a1"

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun bytesHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun ivHex(host: String): String {
        val hostHex = host.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val combined = saltHex + hostHex
        return if (combined.length > 32) combined.substring(0, 32) else combined.padEnd(32, '0')
    }

    private fun cipher(opMode: Int, host: String): Cipher =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(opMode, SecretKeySpec(hexBytes(keyHex), "AES"), IvParameterSpec(hexBytes(ivHex(host))))
        }

    /** AES-CBC(code) as hex - the c query parameter. */
    private fun sealCode(code: String, host: String): String =
        bytesHex(cipher(Cipher.ENCRYPT_MODE, host).doFinal(code.toByteArray(Charsets.UTF_8)))

    private fun unsealPayload(payload: String, host: String): String? = try {
        String(cipher(Cipher.DECRYPT_MODE, host).doFinal(hexBytes(payload)), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val host = origin.substringAfter("//")
        val code = lastSegment(url)
        if (code.isBlank()) return
        val headers = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "$origin/$code"
        )

        // 1) metadata + subtitles
        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        runCatching {
            val meta = JSONObject(app.get("$origin/api/stream?s=$code&ld=1", headers = headers).text)
                .optJSONObject("data")
            meta?.optJSONArray("subtitles")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    pushSub(
                        o.optString("label").takeIf { it.isNotBlank() }
                            ?: o.optString("lang").takeIf { it.isNotBlank() },
                        o.optString("url").takeIf { it.startsWith("http") },
                        seen = seenSubs, subtitleCallback = subtitleCallback
                    )
                }
            }
        }

        // 2) sealed stream config through the tracking call
        val tracking = runCatching {
            app.get("$origin/api/stream/tracking?c=${sealCode(code, host)}&ld=1&transport=body", headers = headers)
        }.getOrNull() ?: return
        val sealed = tracking.headers["x-tracking"]?.takeIf { it.isNotBlank() } ?: return
        val json = unsealPayload(sealed, host) ?: return
        val stream = runCatching { JSONObject(json).optJSONObject("stream") }.getOrNull() ?: return

        val variants = listOfNotNull(
            stream.optString("hls", "").takeIf { it.startsWith("http") },
            stream.optString("tiktok_alt", "").takeIf { it.startsWith("http") },
            stream.optString("tiktok", "").takeIf { it.startsWith("http") }
        )
        if (variants.isEmpty()) return

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        val qualityName = Regex("""(\d{3,4})p""").find(variants.first())?.groupValues?.get(1)?.let { "${it}p" }
        variants.forEachIndexed { i, link ->
            emitLink(
                name, if (i == 0) name else "$name ${i + 1}", link, ExtractorLinkType.M3U8,
                quality = qualityName?.let { getQualityFromName(it) },
                referer = "$origin/",
                headers = mapOf("User-Agent" to DESKTOP_UA),
                localSeen = seenUrls, callback = callback
            )
        }
    }
}

class FileSunny : VidSharedBase() {
    override var name = "FileSunny"
    override var mainUrl = "filesunny-play.com"
}

class TodayFiles : VidSharedBase() {
    override var name = "TodayFiles"
    override var mainUrl = "todayfiles-play.com"
}

// ─────────────────────────────────────────────────────────────
// Vidara  (vidara.to/e/{code})
//
// POST {origin}/api/stream with {"filecode": code, "device": "web", "codecs": []}
// answers {streaming_url, title, subtitles: [{type, language, file_path}]}.
// The stream CDN rejects non browser user agents, so the link carries a
// desktop UA.
// ─────────────────────────────────────────────────────────────

class Vidara : ExtractorApi() {
    override var name = "Vidara"
    override var mainUrl = "vidara.to"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val code = lastSegment(url)
        if (code.isBlank()) return
        val base = urlOrigin(url) ?: return

        val res = runCatching {
            app.post(
                url = "$base/api/stream",
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$base/e/$code",
                    "Content-Type" to "application/json"
                ),
                requestBody = "{\"filecode\":\"$code\",\"device\":\"web\",\"codecs\":[]}"
                    .toRequestBody("application/json".toMediaType())
            ).text
        }.getOrNull() ?: return

        val obj = runCatching { JSONObject(res) }.getOrNull() ?: return
        val streamUrl = obj.optString("streaming_url", "").takeIf { it.startsWith("http") } ?: return

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        obj.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                pushSub(
                    o.optString("language").takeIf { it.isNotBlank() },
                    o.optString("file_path").takeIf { it.startsWith("http") },
                    seen = seenSubs, subtitleCallback = subtitleCallback
                )
            }
        }

        val title = obj.optString("title", "")
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        emitLink(
            name, name, streamUrl, ExtractorLinkType.M3U8,
            quality = getQualityFromName(title).takeIf { it != Qualities.Unknown.value },
            referer = "$base/",
            headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$base/"),
            localSeen = seenUrls, callback = callback
        )
    }
}

// ─────────────────────────────────────────────────────────────
// Byse  (bysetayico.com / bysebuho.com - /e/{code})
//
// Live flow (plain HTTP, no WebView):
//  1. GET  {origin}/api/videos/{code}/embed/details  (x-embed-* headers)
//      -> { embed_frame_url: https://<frame-host>/.../{code} }
//     Only the frame host accepts POSTs.
//  2. POST {frame}/api/videos/access/challenge {} -> {challenge_id, nonce}
//  3. POST {frame}/api/videos/access/attest {challenge_id, nonce, signature,
//      public_key (ES256 JWK), client{...}, storage{}, attributes{entropy}}
//      signature = base64url(P1363 r||s of SHA256withECDSA(nonce)).
//      A minimal client object is rejected - the full browser-like shape works.
//      -> {token, viewer_id, device_id, confidence}
//  4. POST {frame}/api/videos/{code}/embed/captcha {fingerprint} -> PoW
//  5. Solve i: leadingZeroBits(hash(nonce + ":" + i)) >= difficulty,
//     hash = the site's custom ChaCha-like mixer over latin-1 bytes.
//  6. POST .../captcha/verify {pow_token, solution, fingerprint} -> {token}
//  7. POST .../embed/playback {fingerprint} + X-Captcha-Token
//      -> {playback: {version, key_parts[], iv, payload}, tracks[]}
//  8. AES-256-GCM, key = b64d(key_parts[v]) + b64d(key_parts[31-v]) (1 based)
//      -> {sources[], tracks[]}
// ─────────────────────────────────────────────────────────────

open class ByseBase : ExtractorApi() {
    override var name = "Byse"
    override var mainUrl = "bysetayico.com"
    override val requiresReferer = true

    /** the site's custom stream hash (ChaCha-like mixing) from the pow bundle */
    private fun hash(bytes: ByteArray): IntArray {
        fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))
        fun ee(t: IntArray) {
            t[0] = t[0] + t[1]
            t[3] = rotl(t[3] xor t[0], 16)
            t[2] = t[2] + t[3]
            t[1] = rotl(t[1] xor t[2], 12)
            t[0] = t[0] + t[1]
            t[3] = rotl(t[3] xor t[0], 8)
            t[2] = t[2] + t[3]
            t[1] = rotl(t[1] xor t[2], 7)
        }
        val t = intArrayOf(1779033703, 3144134277.toInt(), 1013904242, 2773480762.toInt())
        for (b in bytes) {
            t[0] = t[0] + (b.toInt() and 0xFF)
            t[0] = rotl(t[0], 7)
            ee(t)
        }
        repeat(8) { ee(t) }
        val se = 512
        val et = se - 1
        val r = IntArray(se)
        for (s in 0 until se) {
            ee(t)
            r[s] = t[0] xor t[2]
        }
        repeat(2) {
            for (i in 0 until se) {
                val c = r[i] and et
                var a = r[i] + r[c]
                a = rotl(a, 13)
                a = a xor (r[(i + 1) and et] * -1640531535)
                r[i] = a
                t[0] = t[0] xor a
                ee(t)
            }
        }
        val out = IntArray(8)
        val o = se / 8
        for (s in 0 until 8) {
            ee(t)
            var i = t[0]
            val c = s * o
            for (a in 0 until o) {
                val l = r[c + a]
                i += l
                i = rotl(i, 5)
                i = i xor (l * -2048144777)
            }
            out[s] = i xor t[2]
        }
        return out
    }

    private fun leadingZeroBits(words: IntArray): Int {
        var total = 0
        for (w in words) {
            if (w == 0) {
                total += 32
                continue
            }
            return total + Integer.numberOfLeadingZeros(w)
        }
        return total
    }

    private fun solvePow(nonce: String, difficulty: Int, deadline: Long): String? {
        if (difficulty <= 0) return "0"
        val prefix = (nonce + ":").toByteArray(Charsets.ISO_8859_1)
        var i = 0
        while (System.currentTimeMillis() < deadline) {
            repeat(1024) {
                val input = prefix + i.toString().toByteArray(Charsets.ISO_8859_1)
                if (leadingZeroBits(hash(input)) >= difficulty) return i.toString()
                i++
            }
        }
        return null
    }

    private fun b64UrlDecode(s: String): ByteArray {
        var t = s.replace('-', '+').replace('_', '/')
        t += "=".repeat((4 - t.length % 4) % 4)
        return Base64.decode(t, Base64.DEFAULT)
    }

    private fun b64Url(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** P-256 keypair + SHA256withECDSA(nonce) -> JWK + base64url(r||s) */
    private fun attestSignature(nonce: String): Pair<JSONObject, String>? = runCatching {
        val kpg = java.security.KeyPairGenerator.getInstance("EC")
        kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val sig = java.security.Signature.getInstance("SHA256withECDSA")
        sig.initSign(kp.private)
        sig.update(nonce.toByteArray(Charsets.UTF_8))
        val der = sig.sign()

        var idx = 2 // SEQUENCE tag + length
        fun readInteger(): java.math.BigInteger {
            check(der[idx].toInt() == 0x02) { "bad DER" }
            val len = der[idx + 1].toInt() and 0xFF
            idx += 2
            val v = java.math.BigInteger(1, der.copyOfRange(idx, idx + len))
            idx += len
            return v
        }
        fun to32(v: java.math.BigInteger): ByteArray {
            val b = v.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
            return if (b.size == 32) b else ByteArray(32 - b.size) + b
        }
        val p1363 = to32(readInteger()) + to32(readInteger())

        val pub = (kp.public as java.security.interfaces.ECPublicKey).w
        fun coord(v: java.math.BigInteger) = b64Url(to32(v))
        val jwk = JSONObject()
            .put("kty", "EC")
            .put("crv", "P-256")
            .put("alg", "ES256")
            .put("ext", true)
            .put("key_ops", JSONArray().put("verify"))
            .put("x", coord(pub.affineX))
            .put("y", coord(pub.affineY))
        jwk to b64Url(p1363)
    }.getOrNull()

    private fun emitTracks(tracks: JSONArray?, subtitleCallback: (SubtitleFile) -> Unit) {
        if (tracks == null) return
        for (i in 0 until tracks.length()) {
            val t = tracks.optJSONObject(i) ?: continue
            val subUrl = t.optString("url").ifBlank { t.optString("file") }.ifBlank { t.optString("src") }
            if (!subUrl.startsWith("http")) continue
            val lang = t.optString("label").ifBlank { t.optString("language") }
                .ifBlank { t.optString("lang") }.ifBlank { "Unknown" }
            runCatching { subtitleCallback(SubtitleFile(lang, subUrl)) }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val base = urlOrigin(url) ?: return
        val code = Regex("""/e/([A-Za-z0-9]+)""").find(url)?.groupValues?.getOrNull(1)
            ?: lastSegment(url).takeIf { it.isNotBlank() }
            ?: return

        val embedHeaders = mapOf(
            "x-embed-origin" to (urlOrigin(referer ?: "")?.substringAfter("//") ?: "m1.multimovies.living"),
            "x-embed-referer" to (referer ?: "https://m1.multimovies.living/"),
            "x-embed-parent" to url
        )
        fun apiHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> =
            mapOf(
                "User-Agent" to DESKTOP_UA,
                "Accept" to "*/*",
                "Accept-Language" to "en-US,en;q=0.9",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin"
            ) + embedHeaders + extra

        // 1) details -> live frame host (only the frame host accepts POSTs)
        val details = runCatching {
            app.get("$base/api/videos/$code/embed/details", headers = apiHeaders(mapOf("Referer" to url))).text
        }.getOrNull() ?: return
        val frame = Regex(""""embed_frame_url"\s*:\s*"(https://[^/]+)"""").find(details)
            ?.groupValues?.getOrNull(1) ?: base

        // 2-3) attestation
        val fpJson = runCatching {
            val challenge = JSONObject(
                app.post(
                    "$frame/api/videos/access/challenge",
                    headers = apiHeaders(
                        mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")
                    ),
                    requestBody = "{}".toRequestBody("application/json".toMediaType())
                ).text
            )
            val nonce = challenge.optString("nonce")
            val (jwk, signature) = attestSignature(nonce) ?: return
            val attest = JSONObject()
                .put("viewer_id", "")
                .put("device_id", "")
                .put("challenge_id", challenge.optString("challenge_id"))
                .put("nonce", nonce)
                .put("signature", signature)
                .put("public_key", jwk)
                .put(
                    "client",
                    JSONObject()
                        .put("user_agent", DESKTOP_UA)
                        .put("languages", JSONArray(listOf("en-US", "en")))
                        .put("timezone", "Asia/Kolkata")
                        .put("screen_width", 1920).put("screen_height", 1080).put("color_depth", 24)
                        .put("pixel_ratio", 1.0)
                        .put("hardware_concurrency", 8).put("device_memory", 8).put("touch_points", 0)
                        .put("webgl_vendor", "Google Inc. (NVIDIA)")
                        .put("webgl_renderer", "ANGLE (NVIDIA, NVIDIA GeForce GTX 1650 Direct3D11 vs_5_0 ps_5_0, D3D11)")
                        .put("pointer_type", "mouse")
                        .put("extra", JSONObject().put("vendor", "Google Inc.").put("appVersion", DESKTOP_UA.removePrefix("Mozilla/")))
                        .put(
                            "environment",
                            JSONObject()
                                .put("wd", "false")
                                .put("gl", 0)
                                .put("pt", 0)
                                .put("pf", "Win32")
                                .put("ow", 1920)
                                .put("oh", 1040)
                                .put("av", true)
                                .put("sc", true)
                                .put("wk", JSONObject().put("ua", DESKTOP_UA).put("pf", "Win32"))
                        )
                )
                .put("storage", JSONObject())
                .put("attributes", JSONObject().put("entropy", "medium"))
            JSONObject(
                app.post(
                    "$frame/api/videos/access/attest",
                    headers = apiHeaders(
                        mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")
                    ),
                    requestBody = attest.toString().toRequestBody("application/json".toMediaType())
                ).text
            )
        }.getOrNull()
        val fingerprint = fpJson?.let {
            JSONObject().put("token", it.optString("token"))
                .put("viewer_id", it.optString("viewer_id"))
                .put("device_id", it.optString("device_id"))
                .put("confidence", it.optDouble("confidence", 0.5))
        }

        // 4) captcha challenge
        val challenge = runCatching {
            JSONObject(
                app.post(
                    "$frame/api/videos/$code/embed/captcha",
                    headers = apiHeaders(
                        mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")
                    ),
                    requestBody = (fingerprint?.let { JSONObject().put("fingerprint", it) } ?: JSONObject())
                        .toString().toRequestBody("application/json".toMediaType())
                ).text
            )
        }.getOrNull() ?: return

        val nonce = challenge.optString("pow_nonce")
        val difficulty = challenge.optInt("pow_difficulty", 0)
        val powToken = challenge.optString("pow_token")
        val expires = challenge.optLong("expires_in", 30)
        val solution = solvePow(nonce, difficulty, System.currentTimeMillis() + expires.coerceIn(10, 90) * 1000L)
            ?: return

        // 5) verify -> captcha token
        val verified = runCatching {
            val body = JSONObject().put("pow_token", powToken).put("solution", solution)
            fingerprint?.let { body.put("fingerprint", it) }
            JSONObject(
                app.post(
                    "$frame/api/videos/$code/embed/captcha/verify",
                    headers = apiHeaders(
                        mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")
                    ),
                    requestBody = body.toString().toRequestBody("application/json".toMediaType())
                ).text
            )
        }.getOrNull() ?: return
        if (verified.optString("status") != "ok") return
        val captchaToken = verified.optString("token")

        // 6) playback
        val playbackText = runCatching {
            val body = JSONObject()
            fingerprint?.let { body.put("fingerprint", it) }
            app.post(
                "$frame/api/videos/$code/embed/playback",
                headers = apiHeaders(
                    mapOf(
                        "Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json",
                        "X-Captcha-Token" to captchaToken
                    )
                ),
                requestBody = body.toString().toRequestBody("application/json".toMediaType())
            ).text
        }.getOrNull() ?: return

        val root = runCatching { JSONObject(playbackText) }.getOrNull() ?: return
        val playback = root.optJSONObject("playback") ?: return
        emitTracks(root.optJSONArray("tracks"), subtitleCallback)

        // 7) decrypt: AES-256-GCM, key parts [version, 31-version] (1 based)
        val decrypted = runCatching {
            val v = playback.opt("version").let {
                when (it) {
                    is Int, is Long -> (it as Number).toInt()
                    else -> it?.toString()?.trim()?.removePrefix("v")?.toIntOrNull() ?: 1
                }
            }
            val parts = playback.optJSONArray("key_parts") ?: return
            val i1 = v
            val i2 = 31 - v
            if (i1 < 1 || i2 < 1 || i1 > parts.length() || i2 > parts.length()) return
            val key = b64UrlDecode(parts.optString(i1 - 1)) + b64UrlDecode(parts.optString(i2 - 1))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, b64UrlDecode(playback.optString("iv")))
            )
            JSONObject(String(cipher.doFinal(b64UrlDecode(playback.optString("payload"))), Charsets.UTF_8))
        }.getOrNull() ?: return

        emitTracks(decrypted.optJSONArray("tracks"), subtitleCallback)

        val sources = decrypted.optJSONArray("sources") ?: return
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val streamUrl = src.optString("url").takeIf { it.startsWith("http") } ?: continue
            // ~759KB / ~99kbps dummy clips replace the video when the host
            // decides the embedder is not authorised - skip them
            if (src.optLong("size_bytes", 0) in 1..1_500_000) continue
            if (src.optLong("bitrate_kbps", 0) in 1..200) continue
            val label = src.optString("label").ifBlank { src.optString("quality") }.ifBlank { "Unknown" }
            val mime = src.optString("mime_type")
            val isHls = mime.contains("mpegurl", true) || streamUrl.contains(".m3u8", true)
            emitLink(
                name, "$name · $label", streamUrl,
                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                quality = getQualityFromName(label).takeIf { it != Qualities.Unknown.value },
                referer = frame,
                headers = mapOf("Referer" to "$frame/", "User-Agent" to DESKTOP_UA),
                localSeen = seenUrls, callback = callback
            )
        }
    }
}

class ByseMirror : ByseBase() {
    override var name = "Byse"
    override var mainUrl = "bysebuho.com"
}

// ─────────────────────────────────────────────────────────────
// Packed JW players  (morencius.com / multimoviesshg.com / hanerix.com)
//
// The player picks its source as links.hls4 || links.hls3 || links.hls2 out
// of a packed JWPlayer setup; hls4 is a path relative to the embed origin,
// the others are absolute CDN urls. Caption tracks are plain vtt files in
// the same config. The hosts rotate, so one open base serves every domain.
// ─────────────────────────────────────────────────────────────

open class PackedPlayer : ExtractorApi() {
    override var name = "EarnVids"
    override var mainUrl = "morencius.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val html = runCatching {
            app.get(url, headers = mapOf("User-Agent" to DESKTOP_UA), referer = referer ?: origin).text
        }.getOrNull() ?: return

        val packed = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\.split\('\|'\)\)\)""")
            .find(html)?.value
            ?: Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\}\('[\s\S]+?'\.split\('\|'\)""")
                .find(html)?.value
            ?: return
        val unpacked = JsUnpacker(packed).unpack() ?: return

        val hls4 = Regex("""["']hls4["']\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
        val hls3 = Regex("""["']hls3["']\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
        val hls2 = Regex("""["']hls2["']\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)

        val m3u8 = listOfNotNull(hls4, hls3, hls2)
            .firstOrNull { it.isNotBlank() }
            ?.let {
                if (it.startsWith("http")) it
                else origin.trimEnd('/') + (if (it.startsWith("/")) it else "/$it")
            }
            ?: Regex("""(https?://[^"'\s\\]+(?:master\.txt|master\.m3u8|\.m3u8)[^"'\s\\]*)""")
                .find(unpacked)?.groupValues?.get(1)
            ?: Regex("""file\s*:\s*["'](https?://[^"']+)["']""").find(unpacked)?.groupValues?.get(1)
            ?: return

        // caption tracks
        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        Regex("""file\s*:\s*["'](https?://[^"']+\.vtt[^"']*)["'][^}]*?(?:label\s*:\s*["']([^"']+)["'])?""")
            .findAll(unpacked).forEach { m ->
                pushSub(
                    m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "English",
                    m.groupValues[1],
                    seen = seenSubs, subtitleCallback = subtitleCallback
                )
            }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        val qualityName = Regex("""(\d{3,4})p""").find(m3u8)?.groupValues?.get(1)?.let { "${it}p" }
        emitLink(
            name, name, m3u8, ExtractorLinkType.M3U8,
            quality = qualityName?.let { getQualityFromName(it) },
            referer = origin,
            headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$origin/"),
            localSeen = seenUrls, callback = callback
        )
    }
}

class StreamHG : PackedPlayer() {
    override var name = "StreamHG"
    override var mainUrl = "multimoviesshg.com"
}

class Hanerix : PackedPlayer() {
    override var name = "StreamHG"
    override var mainUrl = "hanerix.com"
}
