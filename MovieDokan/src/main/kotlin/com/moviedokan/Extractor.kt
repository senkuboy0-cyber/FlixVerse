package com.moviedokan

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.net.URI
import java.security.MessageDigest
import org.jsoup.nodes.Document
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import com.lagradost.cloudstream3.utils.getQualityFromName

// ─────────────────────────────────────────────────────────────
// File hosts handed out by the download sections.
//
// Filepress  : filebee.live / filepress.lat SPA platform. Every action is a
//              JSON API gated by the server; Cloudflare guards the domain, so
//              the first page request runs through CloudflareKiller.
// Buzzheavier: page -> <a hx-get=".../download?t=..."> -> same url with
//              HX-Request:true answers an HX-Redirect header holding the
//              direct CDN url (ts.buzzheavier.com/d/...).
// VikingFile : turnstile-protected page. After the widget is solved its script
//              assigns the direct link to #download-link; a WebView script
//              polls that attribute, forces the navigation and the resolver
//              captures the media request.
// GoFile     : store urls die when the transfer cache expires. The guest API
//              is used instead: POST /accounts -> token, then
//              /contents/<id>?wt= where wt = sha256(ua::lang::id::4h-bucket::salt).
// XCloud     : landing carries a /stream_ player page (__XCLOUD_PLAYER__
//              config -> /redirect/cloud|cloud2 302 onto R2/Wasabi direct
//              files) and a "Generate Direct Download Link" server list
//              whose Download buttons ([20GBPS]/[Cloud]/[10Gbps]/[GoFile]/
//              [Odin]/[Telegram]) resolve onto direct files or other
//              extractors. All sources resolve concurrently and every
//              xcloud* domain routes through the single XCloud
//              registration (mainUrl "xcloud", GET-only redirects).
// ─────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
fun getBaseUrl(url: String): String {
    return try {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}"
    } catch (_: Exception) {
        url
    }
}

/** numeric quality (720 / 1080 / 2160) from a file name, or Qualities.Unknown */
fun getIndexQuality(str: String?): Int {
    if (str.isNullOrBlank()) return Qualities.Unknown.value
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return when {
        str.lowercase().contains("4k") -> 2160
        str.lowercase().contains("2k") -> 1440
        else -> Qualities.Unknown.value
    }
}

/** Follows a redirect chain (max 7 hops) to the final url */
suspend fun resolveFinalUrl(startUrl: String, referer: String? = null): String? {
    var currentUrl = startUrl
    repeat(7) {
        val res = runCatching {
            app.head(currentUrl, allowRedirects = false, timeout = 4000L, referer = referer)
        }.getOrNull() ?: return null

        val location = res.headers["Location"] ?: res.headers["location"]
        if (location.isNullOrEmpty()) return currentUrl
        currentUrl = location
    }
    return currentUrl
}

/** hex sha-256 of a utf-8 string */
fun sha256Hex(input: String): String {
    return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

// ─────────────────────────────────────────────────────────────
// Buzzheavier  (buzzheavier.com/<id>)
// ─────────────────────────────────────────────────────────────

open class BuzzHeavierBase : ExtractorApi() {
    override var name = "Buzzheavier"
    override var mainUrl = "buzzheavier"
    override val requiresReferer = false

    companion object {
        private val FILE_ID = Regex("""([a-z0-9]{8,20})/?(?:\?[^/]*)?$""", RegexOption.IGNORE_CASE)
        private val HX_GET = Regex("""<a[^>]*hx-get=["']([^"']*download[^"']*)["']""", RegexOption.IGNORE_CASE)
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = runCatching { getBaseUrl(resolveFinalUrl(url) ?: url) }.getOrDefault("https://buzzheavier.com")

            // pass Cloudflare on the file page
            val cf = CloudflareKiller()
            val page = runCatching {
                app.get("$base/${fileIdOf(url)}", referer = referer, interceptor = cf, timeout = 60).text
            }.getOrElse {
                app.get("$base/${fileIdOf(url)}", referer = referer, timeout = 60).text
            }

            // the page's htmx button carries the tokenized download url
            val hxGet = HX_GET.find(page)?.groupValues?.get(1)
                ?: run {
                    // fallback: any href that looks like the download step
                    Regex("""href=["']([^"']*/download[^"']*)["']""", RegexOption.IGNORE_CASE)
                        .find(page)?.groupValues?.get(1)
                } ?: return

            val tokenLink = when {
                hxGet.startsWith("http") -> hxGet
                else -> "$base/${hxGet.trimStart('/')}"
            }

            // the htmx request answers with the direct link in a response header
            val res = app.get(
                tokenLink,
                headers = mapOf(
                    "HX-Request" to "true",
                    "HX-Current-URL" to "$base/${fileIdOf(url)}",
                    "Sec-Fetch-Dest" to "empty",
                    "Sec-Fetch-Mode" to "cors",
                    "Sec-Fetch-Site" to "same-origin",
                    "Accept" to "*/*",
                    "Referer" to "$base/${fileIdOf(url)}"
                ),
                allowRedirects = false,
                timeout = 60
            )

            val direct = res.headers["HX-Redirect"]
                ?: res.headers["hx-redirect"]
                ?: res.headers["Location"]
                ?: res.headers["location"]

            if (direct != null && direct.startsWith("http")) {
                emit(direct, callback)
                return
            }

            // some deployments answer with the link in the body instead
            val body = res.text
            Regex("""https?://[^\s"'<>]+""").findAll(body)
                .map { it.value }
                .firstOrNull { it.contains("download", true) || MEDIA_FILTER.containsMatchIn(it) }
                ?.let { emit(it, callback) }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    private fun fileIdOf(url: String): String {
        return url.trimEnd('/').substringAfterLast('/')
            .takeIf { it.matches(FILE_ID) }
            ?: FILE_ID.find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/')
    }

    private suspend fun emit(link: String, callback: (ExtractorLink) -> Unit) {
        callback.invoke(
            newExtractorLink("Buzzheavier", "Buzzheavier", link, ExtractorLinkType.VIDEO) {
                this.quality = getIndexQuality(link)
            }
        )
    }

    private val MEDIA_FILTER = Regex("""\.(mkv|mp4|avi|webm|m4v|ts)(\?|$)""", RegexOption.IGNORE_CASE)
}

// ─────────────────────────────────────────────────────────────
// VikingFile  (vikingfile.com/f/<id>, vik1ngf1le.online/f/<id>, ...)
// ─────────────────────────────────────────────────────────────

open class VikingFileBase : ExtractorApi() {
    override var name = "VikingFile"
    override var mainUrl = "vikingfile"
    override val requiresReferer = false

    companion object {
        private val MEDIA_EXT = Regex(
            """\.(mkv|mp4|avi|webm|ogg|m4v)(\?[^"']*)?$""",
            RegexOption.IGNORE_CASE
        )

        // the page script fills this anchor once the turnstile is solved
        private val HREF_SCRIPT = """
            (function(){
                try {
                    var el = document.getElementById('download-link');
                    var u = el && el.getAttribute ? (el.getAttribute('href') || '') : '';
                    if (u && /^https?:\/\/[^\s]+\.(mkv|mp4|avi|webm|ogg|m4v)(\?[^\s]*)?$/i.test(u)) {
                        if (!window.__vikCaptured) {
                            window.__vikCaptured = u;
                            window.location.href = u;
                        }
                        return u;
                    }
                } catch (e) {}
                return '';
            })()
        """.trimIndent()
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // resolve the current deployment (the brand 302-hops between domains)
            val pageUrl = runCatching { resolveFinalUrl(url, referer) }.getOrNull() ?: url

            var captured: String? = null

            val (fixed, extras) = WebViewResolver(
                interceptUrl = MEDIA_EXT,
                useOkhttp = false, // turnstile needs the real WebView network stack
                script = HREF_SCRIPT,
                scriptCallback = { result ->
                    val href = result.trim().trim('"').trim()
                    if (href.startsWith("http") && MEDIA_EXT.containsMatchIn(href)) {
                        captured = href
                    }
                },
                timeout = 70_000L
            ).resolveUsingWebView(pageUrl, referer = pageUrl)

            val link = fixed?.url?.toString()
                ?: extras.firstOrNull()?.url?.toString()
                ?: captured

            if (link != null && link.startsWith("http")) {
                callback.invoke(
                    newExtractorLink("VikingFile", "VikingFile", link, ExtractorLinkType.VIDEO) {
                        this.quality = getIndexQuality(link)
                    }
                )
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// GoFile  (gofile.io/d/<code>, store*.gofile.io/download/web/<uuid>/<name>)
// ─────────────────────────────────────────────────────────────

open class GoFileBase : ExtractorApi() {
    override var name = "GoFile"
    override var mainUrl = "gofile.io"
    override val requiresReferer = false

    companion object {
        // salt used by the site's own wt generator (wt.obf.js)
        private const val WT_SALT = "12af056dacea0b"
        private const val WT_LANG = "en-US"

        private val UUID_REGEX = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
        private val CODE_REGEX = Regex("""gofile\.io/d/([A-Za-z0-9]{6,16})""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // 1) an already direct store url is emitted as-is when it still serves
            if (url.contains(".gofile.io/download/")) {
                if (storeUrlAlive(url)) {
                    emit(url, callback)
                }
                val storeId = UUID_REGEX.find(url)?.value
                if (storeId != null) {
                    resolveThroughApi(storeId, callback)
                }
                return
            }

            // 2) page url -> content id
            val code = CODE_REGEX.find(url)?.groupValues?.get(1)
                ?: UUID_REGEX.find(url)?.value
                ?: url.trimEnd('/').substringAfterLast('/')

            resolveThroughApi(code, callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /**
     * HEAD probe: a live store link answers 200 (or hops between store hosts).
     * A dead one redirects back onto the gofile.io/d/<code> page.
     */
    private suspend fun storeUrlAlive(url: String): Boolean {
        return runCatching {
            val res = app.head(url, timeout = 15000)
            val finalUrl = res.url
            res.code in 200..299 && !finalUrl.contains("gofile.io/d/")
        }.getOrDefault(false)
    }

    /**
     * Guest-account API flow.
     * POST /accounts -> {"data":{"token":..}}, then
     * GET /contents/<id>?wt=<hash> where wt mirrors the site's wt.obf.js:
     *   sha256("<ua>::<lang>::<contentId>::<4h bucket>::$WT_SALT")
     */
    private suspend fun resolveThroughApi(contentId: String, callback: (ExtractorLink) -> Unit) {
        runCatching {
            val token = app.post(
                "https://api.gofile.io/accounts",
                headers = mapOf("Content-Type" to "application/json"),
                json = emptyMap<String, String>(),
                timeout = 60
            ).parsedSafe<Map<String, Any?>>()
                ?.let { (it["data"] as? Map<*, *>)?.get("token") as? String }
                ?: return

            val bucket = System.currentTimeMillis() / 1000 / 14400
            val wt = sha256Hex("$USER_AGENT::$WT_LANG::$contentId::$bucket::$WT_SALT")

            val json = app.get(
                "https://api.gofile.io/contents/$contentId",
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "Accept-Language" to WT_LANG,
                    "Accept" to "application/json"
                ),
                params = mapOf("wt" to wt),
                timeout = 60
            ).parsedSafe<Map<String, Any?>>()

            if (json?.get("status") != "ok") return
            val data = json["data"] as? Map<*, *> ?: return

            val links = mutableListOf<Pair<String, String?>>() // url to name
            collectContentLinks(data, links)

            // the download links of the file are served by the store hosts
            for ((link, name) in links.distinctBy { it.first }) {
                if (!link.contains("gofile.io")) continue
                callback.invoke(
                    newExtractorLink("GoFile", "GoFile", link, ExtractorLinkType.VIDEO) {
                        this.quality = getIndexQuality(name ?: link)
                    }
                )
            }
        }
    }

    /** depth-first walk over the contents tree (folder -> children -> files) */
    private fun collectContentLinks(node: Map<*, *>, out: MutableList<Pair<String, String?>>) {
        (node["link"] as? String)?.takeIf { it.startsWith("http") }?.let { out.add(it to node["name"] as? String) }
        val children = node["children"] as? Map<*, *> ?: return
        for (child in children.values) {
            (child as? Map<*, *>)?.let { collectContentLinks(it, out) }
        }
    }

    private suspend fun emit(link: String, callback: (ExtractorLink) -> Unit) {
        callback.invoke(
            newExtractorLink("GoFile", "GoFile", link, ExtractorLinkType.VIDEO) {
                this.quality = getIndexQuality(link)
            }
        )
    }

}

// ─────────────────────────────────────────────────────────────
// XCloud  (xcloud1.space/<id>, xcloud1.sbs/<id>, xcloud.asia/<id> ...)
//
// Domains confirmed live 2026-12 (all behind Cloudflare):
//   xcloud1.space / xcloud1.sbs / xcloud.asia and the wildcard
//   subdomains new1-new4.xcloud.asia, new.xcloud.asia, stream.xcloud.asia,
//   cdn.xcloud.asia, www.xcloud.asia. They rotate, so ONE registration with
//   mainUrl "xcloud" is used: loadExtractor matches by startsWith(mainUrl)
//   or Levenshtein>80, which routes every xcloud* host here, present and
//   future. A host guard in getUrl keeps unrelated cloud* hosts out.
//
// Landing  https://xcloud1.space/<id>
//   • "Online Streaming"  -> /stream_<id>
//       window.__XCLOUD_PLAYER__ = { primaryUrl, wasabiUrl, hlsUrl, rawSubs }
//       /redirect/cloud|cloud2  --GET 302--> R2 / Wasabi direct
//   • "Generate Direct Download Link" -> https://<mirror>/<id>?token=...
//       Download [20GBPS]  -> R2 direct
//       Download [Cloud]   -> R2 direct
//       Download [10Gbps]  -> kados.saveforest.beauty/?id=... -> /api/status
//       Download [GoFile]  -> gofile.io/d/CODE  -> loadExtractor(GoFile)
//       Download [Odin]    -> odinfile.site/f/CODE (turnstile) -> WebView
//       Download [Telegram] -> skipped
//
// /redirect endpoints reject HEAD (CF 403) — always use GET.
// Every independent fetch (stream page, generate page, landing buttons,
// player candidates) runs concurrently via amap/async, so one blocked
// source can never stall the others.
// ─────────────────────────────────────────────────────────────

open class XCloudBase : ExtractorApi() {
    override var name = "XCloud"
    override var mainUrl = "xcloud"
    override val requiresReferer = false

    companion object {
        private val PLAYER_CONFIG = Regex("""__XCLOUD_PLAYER__\s*=\s*\{([\s\S]*?)\};""")
        private val PLAYER_PRIMARY = Regex("""primaryUrl\s*:\s*"([^"]+)"""")
        private val PLAYER_WASABI = Regex("""wasabiUrl\s*:\s*"([^"]+)"""")
        private val PLAYER_HLS = Regex("""hlsUrl\s*:\s*"([^"]+)"""")
        private val RAW_SUBS = Regex("""rawSubs\s*:\s*(\[[\s\S]*?\])""")
        private val SUB_URL = Regex(""""(?:url|file|src)"\s*:\s*"([^"]+)"""")
        private val SUB_LABEL = Regex(""""(?:label|lang|language|name)"\s*:\s*"([^"]+)"""")

        private val MEDIA_EXT = Regex(
            """\.(m3u8|mp4|mkv|webm|avi|m4v|ts)(\?|$)""",
            RegexOption.IGNORE_CASE
        )
        private val STORAGE_HOST = Regex(
            """(r2\.dev|r2\.cloudflarestorage\.com|wasabisys\.com|googleusercontent\.com)""",
            RegexOption.IGNORE_CASE
        )
        private val SKIP_HREF = Regex(
            """(telegram|t\.me|facebook|twitter|discord|youtube|valueformoney|/cgi/|/cdn-cgi|/dmca|/login|/register|/admin|\.css|\.js|\.png|\.jpg|\.svg|\.ico)""",
            RegexOption.IGNORE_CASE
        )

        private val KADOS_HOST = Regex("""kados\.(saveforest\.beauty|pages\.dev)""", RegexOption.IGNORE_CASE)
        private val GOFILE_HOST = Regex("""gofile\.io""", RegexOption.IGNORE_CASE)
        private val ODIN_HOST = Regex("""odinfile\.(site|com)""", RegexOption.IGNORE_CASE)
    }

    private suspend fun fetchHtml(url: String, referer: String? = null): Pair<String, String>? {
        return runCatching {
            val res = app.get(
                url,
                referer = referer,
                interceptor = CloudflareKiller(),
                timeout = 60,
                headers = mapOf("User-Agent" to USER_AGENT)
            )
            Pair(res.text, res.url.takeIf { it.startsWith("http") } ?: url)
        }.getOrElse {
            runCatching {
                val res = app.get(url, referer = referer, timeout = 60)
                Pair(res.text, res.url.takeIf { it.startsWith("http") } ?: url)
            }.getOrNull()
        }
    }

    private fun absUrl(path: String, base: String): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("/") -> getBaseUrl(base) + path
        else -> base.trimEnd('/') + "/" + path
    }

    private suspend fun emitLink(
        label: String,
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        preferM3u8: Boolean = false
    ) {
        val type = if (preferM3u8 || url.contains(".m3u8", true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }
        callback.invoke(
            newExtractorLink(name, label, url, type) {
                this.quality = getIndexQuality(url)
                this.headers = mapOf(
                    "Referer" to referer,
                    "User-Agent" to USER_AGENT
                )
            }
        )
    }

    private fun isDirectMedia(url: String): Boolean {
        return MEDIA_EXT.containsMatchIn(url) || STORAGE_HOST.containsMatchIn(url)
    }

    /** Single-hop GET redirect — never HEAD (CF 403 on /redirect). */
    private suspend fun followRedirect(url: String, referer: String): String {
        val res = runCatching {
            app.get(
                url,
                allowRedirects = false,
                timeout = 15_000L,
                referer = referer,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,*/*"
                )
            )
        }.getOrNull() ?: return url

        val location = res.headers["Location"] ?: res.headers["location"]
        if (location.isNullOrBlank()) return res.url.takeIf { it.startsWith("http") } ?: url
        return when {
            location.startsWith("http://") || location.startsWith("https://") -> location
            location.startsWith("/") -> getBaseUrl(url) + location
            else -> url.substringBeforeLast('/') + "/" + location
        }
    }

    private suspend fun resolveDownloadButton(
        href: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val hop = followRedirect(href, referer)
        if (hop.isBlank()) return

        // R2 / direct file
        if (isDirectMedia(hop)) {
            emitLink(label, hop, referer, callback)
            return
        }

        // GoFile
        if (GOFILE_HOST.containsMatchIn(hop)) {
            val ok = runCatching {
                loadExtractor(hop, referer, subtitleCallback, callback)
            }.getOrDefault(false)
            if (ok) return
            emitLink(label, hop, referer, callback)
            return
        }

        // 10Gbps (kados)
        if (KADOS_HOST.containsMatchIn(hop) || hop.contains("saveforest", true)) {
            val finalUrl = resolveKados(hop, referer)
            if (finalUrl != null && finalUrl.startsWith("http")) {
                if (!isDirectMedia(finalUrl)) {
                    val loaded = runCatching {
                        loadExtractor(finalUrl, hop, subtitleCallback, callback)
                    }.getOrDefault(false)
                    if (loaded) return
                }
                emitLink(label, finalUrl, hop, callback)
                return
            }
            resolveViaWebView(hop, referer, label, callback)
            return
        }

        // Odin (turnstile)
        if (ODIN_HOST.containsMatchIn(hop)) {
            val loaded = runCatching {
                loadExtractor(hop, referer, subtitleCallback, callback)
            }.getOrDefault(false)
            if (loaded) return
            resolveViaWebView(hop, referer, label, callback)
            return
        }

        // unknown host
        val loaded = runCatching {
            loadExtractor(hop, referer, subtitleCallback, callback)
        }.getOrDefault(false)
        if (loaded) return
        if (resolveViaWebView(hop, referer, label, callback)) return
        if (hop.startsWith("http") && !SKIP_HREF.containsMatchIn(hop)) {
            emitLink(label, hop, referer, callback)
        }
    }

    /** kados.saveforest.beauty/?id=... -> GET /api/status?id=...&_t=... */
    private suspend fun resolveKados(pageUrl: String, referer: String): String? {
        return runCatching {
            val id = pageUrl.substringAfter("id=", "").substringBefore("&").trim()
            if (id.isBlank()) return@runCatching null

            runCatching { app.get(pageUrl, referer = referer, timeout = 30) }

            val apiHost = getBaseUrl(pageUrl)
            repeat(6) { attempt ->
                val api = "$apiHost/api/status?id=$id&_t=${System.currentTimeMillis()}"
                val body = app.get(
                    api,
                    referer = pageUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "application/json, text/plain, */*",
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    timeout = 30
                ).text

                val urlMatch = Regex(
                    """"(?:url|downloadUrl|redirect|link)"\s*:\s*"([^"]+)""""
                ).find(body)?.groupValues?.get(1)
                    ?.replace("\\/", "/")
                    ?.replace("\\u0026", "&")

                if (urlMatch != null && urlMatch.startsWith("http")) {
                    val nested = urlMatch.substringAfter("url=", "").takeIf {
                        urlMatch.contains("pages.dev", true) && it.startsWith("http")
                    }
                    return@runCatching nested ?: urlMatch
                }

                if (body.contains("invalid", true) || body.contains("expired", true)) {
                    return@runCatching null
                }
                delay(1500L + attempt * 500L)
            }
            null
        }.getOrNull()
    }

    private suspend fun resolveViaWebView(
        pageUrl: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return runCatching {
            var captured: String? = null
            val (fixed, extras) = WebViewResolver(
                interceptUrl = MEDIA_EXT,
                useOkhttp = false,
                timeout = 70_000L,
                script = """
                    (function(){
                        try {
                            var a = document.querySelector('a#download-link, a.btn-download-lg, a[href*=".mkv"], a[href*=".mp4"]');
                            var u = a && a.href ? a.href : '';
                            if (u && /^https?:\/\//i.test(u)) {
                                window.location.href = u;
                                return u;
                            }
                        } catch(e) {}
                        return '';
                    })()
                """.trimIndent(),
                scriptCallback = { result ->
                    val href = result.trim().trim('"').trim()
                    if (href.startsWith("http")) captured = href
                }
            ).resolveUsingWebView(pageUrl, referer = referer)

            val link = fixed?.url?.toString()
                ?: extras.firstOrNull()?.url?.toString()
                ?: captured

            if (link != null && link.startsWith("http")) {
                emitLink(label, link, pageUrl, callback)
                true
            } else false
        }.getOrDefault(false)
    }

    private suspend fun extractFromStreamPage(
        html: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val unescaped = html.replace("\\/", "/")
        val block = PLAYER_CONFIG.find(unescaped)?.groupValues?.get(1) ?: unescaped

        val candidates = linkedMapOf<String, Pair<String, Boolean>>()

        PLAYER_PRIMARY.find(block)?.groupValues?.get(1)?.let {
            candidates[absUrl(it, pageUrl)] = "XCloud [Cloud]" to false
        }
        PLAYER_WASABI.find(block)?.groupValues?.get(1)?.let {
            candidates[absUrl(it, pageUrl)] = "XCloud [20GBPS]" to false
        }
        PLAYER_HLS.find(block)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() && !it.equals("null", true) }
            ?.let { candidates[absUrl(it, pageUrl)] = "XCloud [HLS]" to true }

        Regex("""<video[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.get(1)?.let {
                candidates.putIfAbsent(absUrl(it, pageUrl), "XCloud [Direct]" to false)
            }

        // resolve every player candidate at once — a hung redirect can no
        // longer block the remaining ones
        candidates.amap { (path, meta) ->
            if (SKIP_HREF.containsMatchIn(path)) return@amap
            val (label, isHls) = meta
            val target = runCatching { followRedirect(path, pageUrl) }.getOrDefault(path)
            if (!target.startsWith("http")) return@amap
            emitLink(label, target, pageUrl, callback, preferM3u8 = isHls)
        }

        RAW_SUBS.find(block)?.groupValues?.get(1)?.let { arr ->
            Regex("""\{[^{}]+\}""").findAll(arr).forEach { objMatch ->
                val obj = objMatch.value
                val subUrl = SUB_URL.find(obj)?.groupValues?.get(1) ?: return@forEach
                if (!subUrl.startsWith("http") && !subUrl.startsWith("/")) return@forEach
                val subLabel = SUB_LABEL.find(obj)?.groupValues?.get(1) ?: "Subtitle"
                runCatching {
                    subtitleCallback.invoke(newSubtitleFile(subLabel, absUrl(subUrl, pageUrl)))
                }
            }
        }

        org.jsoup.Jsoup.parse(html, pageUrl)
            .select("a[href*=subtitle], a[href*=/sub]")
            .forEach { a ->
                val href = a.attr("abs:href")
                if (href.startsWith("http") && !SKIP_HREF.containsMatchIn(href)) {
                    runCatching {
                        subtitleCallback.invoke(newSubtitleFile(a.text().ifBlank { "Subtitle" }, href))
                    }
                }
            }
    }

    private suspend fun extractFromGeneratePage(
        html: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val doc = org.jsoup.Jsoup.parse(html, pageUrl)
        val seen = linkedSetOf<String>()

        val actions = doc.select("a[href]").mapNotNull { a ->
            val text = a.text().trim()
            val href = a.attr("abs:href").ifBlank { absUrl(a.attr("href"), pageUrl) }
            if (!href.startsWith("http")) return@mapNotNull null
            if (SKIP_HREF.containsMatchIn(href) || SKIP_HREF.containsMatchIn(text)) return@mapNotNull null
            if (text.contains("Telegram", true)) return@mapNotNull null

            val isDownloadBtn = text.contains("Download", true) || href.contains("/redirect/", true)
            if (!isDownloadBtn) return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null

            val bracket = text.substringAfter('[', "").substringBefore(']', "").trim()
            val label = when {
                bracket.isNotBlank() -> "XCloud [$bracket]"
                text.isNotBlank() && text.length <= 28 -> "XCloud $text"
                else -> "XCloud Direct"
            }
            href to label
        }

        // every download button resolves concurrently — when one server is
        // down or blocked the rest still come through
        actions.amap { (href, label) ->
            runCatching {
                resolveDownloadButton(href, pageUrl, label, subtitleCallback, callback)
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // loadExtractor falls back to fuzzy host matching, so unrelated
            // cloud* hosts (cloudfront etc.) must never be parsed
            val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
            if (!host.contains("xcloud")) return

            val (html, finalUrl) = fetchHtml(url, referer) ?: return
            val doc = org.jsoup.Jsoup.parse(html, finalUrl)

            val isStreamPage = finalUrl.contains("/stream_", true) ||
                html.contains("__XCLOUD_PLAYER__")

            val streamHref = doc.select("a[href]")
                .firstOrNull { a ->
                    a.text().contains("Online Streaming", true) ||
                        a.attr("href").contains("/stream_", true)
                }?.attr("abs:href")
                ?.takeIf { it.startsWith("http") }

            val generateHref = doc.select("a[href]")
                .firstOrNull { a -> a.text().contains("Generate Direct Download", true) }
                ?.attr("abs:href")
                ?.takeIf { it.startsWith("http") }

            // subtitle button of the landing / server list page
            doc.select("a[href*=subtitle]").forEach { a ->
                val href = a.attr("abs:href")
                if (href.startsWith("http") && !SKIP_HREF.containsMatchIn(href)) {
                    runCatching {
                        subtitleCallback.invoke(newSubtitleFile(a.text().ifBlank { "Subtitle" }, href))
                    }
                }
            }

            // stream page, server list and landing buttons all resolve at the
            // same time — a Cloudflare block on any one of them cannot stop
            // the others from yielding links
            coroutineScope {
                listOf(
                    async {
                        if (isStreamPage) runCatching {
                            extractFromStreamPage(html, finalUrl, subtitleCallback, callback)
                        }
                    },
                    async {
                        if (streamHref != null && !isStreamPage) runCatching {
                            fetchHtml(streamHref, finalUrl)?.let { (sHtml, sUrl) ->
                                extractFromStreamPage(sHtml, sUrl, subtitleCallback, callback)
                            }
                        }
                    },
                    async {
                        if (generateHref != null) runCatching {
                            fetchHtml(generateHref, finalUrl)?.let { (gHtml, gUrl) ->
                                extractFromGeneratePage(gHtml, gUrl, subtitleCallback, callback)
                            }
                        }
                    },
                    async {
                        if (generateHref == null && html.contains("Download [", true)) runCatching {
                            extractFromGeneratePage(html, finalUrl, subtitleCallback, callback)
                        }
                    }
                ).awaitAll()
            }
        } catch (_: Exception) {
        }
    }
}

/**
 * Every XCloud domain routes through the open XCloudBase above (the only
 * class the plugin registers): loadExtractor matches by startsWith(mainUrl)
 * (xcloud1.space, xcloud1.sbs, xcloud.asia, ...) or by fuzzy host match >80
 * (new1-new4.xcloud.asia, stream.xcloud.asia, cdn., www., future rotations),
 * so mainUrl "xcloud" alone covers all of them — no per-domain classes.
 */


// ═══════════════════════════════════════════════════════════════
//  Gdflix  (merged in from GdflixExtractor.kt)
// ═══════════════════════════════════════════════════════════════

// ═════════════════════════════════════════════════════════════════════════════════════
//  GDFlix file page extractor — MGT, GoFile, MegaUp and 1Fichier are resolved
//  inside this file; no extra classes and no extra registrations are needed.
// ═════════════════════════════════════════════════════════════════════════════════════
//
//  Registration: a single bare-brand mainUrl covers every domain rotation
//  (new12.gdflix.io, new10.gdflix.io, gdflix.vip, gdflix.net, …). Cloudstream
//  matches extractors in two passes (loadExtractor in the library):
//    1. startsWith:  "gdflix.lat/file/…" style apex urls match "gdflix"
//    2. fuzzy:       Levenshtein.partialRatio("gdflix", "new12.gdflix.io/…") = 100
//
//  Button map:
//   DIRECT SERVER [MGT]    https://transfer.it/t/<id>
//     → MEGA web api: POST g.api.mega.co.nz/cs?x=<id>  [{"a":"f","c":1,"r":1}]
//       pick the biggest file node (t==0) → GET …/cs/g?x=<id>&n=<node>&fn=video.mkv
//       (Referer https://transfer.it/, no redirects) → 302 Location =
//       a signed userstorage.mega.co.nz file, range capable.
//       Old pages link the file directly in the href — emitted as-is.
//   CLOUD DOWNLOAD [R2]    https://fastcdn-dl.pages.dev/?url=<urlencoded r2 url>
//     → decode the `url` param → the signed pub-*.r2.dev/<hash>?token=<ts> file.
//       Old pages use a signed redirect — followed instead.
//   FAST CLOUD / QUICK DL  /cflare/<ts>/<fileId> landing page
//     → the a.btn anchors ("Cloud Resume Download" / "Quick Download") end in
//       ".mkv.zip?bytes=<size>" on the gdflix workers.dev / quick.cloudpaglu.site
//       mirrors → strip ".zip", %20-encode the spaces.
//   GOFILE [MIRRORS]       https://validate.multiup2.workers.dev/<hash>
//   GOFILE [GENERATE]      /realtime/multiup.php?upload=<id> → goflix.sbs/en/mirror/<hash>
//   GOFILE [MULTIUP]       (older pages) goflix.sbs/… mirror lists
//     The mirror page carries one section per host (nameHost= / link= attributes):
//       gofile.io    → https://gofile.io/d/<code> … api flow:
//                      POST api.gofile.io/accounts → anonymous token;
//                      wt = sha256("<ua>::en-US::<token>::<4h-bucket>::<salt>");
//                      GET api.gofile.io/contents/<code> (Bearer + X-Website-Token
//                      + X-BL) → data.children[].link =
//                      file-<region>.gofile.io/download/web/…, played with the
//                      Cookie "accountToken=<token>".
//       megaup.net   → the page embeds the direct link inside its countdown JS:
//                      https://download.megaup.net/?url=<blob> — a plain regex
//                      finds it, no countdown wait. The download host is behind a
//                      Cloudflare challenge, so the link is warmed through
//                      CloudflareKiller with a 1-byte range request and emitted
//                      with the solved cookie + WebView UA + Referer. When the
//                      challenge cannot be solved nothing is emitted (the link
//                      would be refused anyway).
//       1fichier.com → the file page form posts the hidden `adz` token to
//                      https://<id>.1fichier.com/ whose 302 Location is the file.
//                      The host hides the form from datacenter IPs — on a normal
//                      client this either works or nothing is emitted.
//       UseNet       → /download-fast/… is an ad redirect — skipped.
//   PixelDrain DL          pixeldrain.*/u/<id> → <host>/api/file/<id>?download
//   FSL / ZIPDISK / the legacy DIRECT SERVER button stay supported.
//   DRIVEBOT [50MB/S]      host unreachable — skipped.
//   Telegram File          webapp that ad-redirects without a full browser — skipped.
//   Login To DL [10GBPS]   login gated — skipped.   Instant DL — disabled.
//
//  Naming: link names are "Gdflix•<Server>•<quality>" — e.g. Gdflix•Mgt•1080,
//  Gdflix•R2•720, Gdflix•Gofile•720, Gdflix•Pixle•720. The quality token
//  (1080/720/4K …) comes from the file name and is part of the link name, so the
//  numeric quality stays Unknown — the app renders
//  "$name ${Qualities.getStringByInt(quality)}" and Unknown renders empty, which
//  keeps the resolution from appearing twice. GDFlix pages carry no subtitles.
// ═════════════════════════════════════════════════════════════════════════════════════

// ─────────────────────────────────────────────────────────────────────────────────────
// gd- prefixed helpers (no clash when this file sits beside other extractors)
// ─────────────────────────────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
private fun gdBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
        url
    }
}

/** quality token out of a file name ("…1080p…" -> "1080", "…4K…" -> "4K") — the
 *  third bullet segment of the link name; null when the name has no resolution */
private fun gdQualityToken(str: String?): String? {
    if (str.isNullOrBlank()) return null
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.let { return it }
    return when {
        str.contains("4k", ignoreCase = true) -> "4K"
        str.contains("2160", ignoreCase = true) -> "2160"
        str.contains("1440", ignoreCase = true) -> "1440"
        else -> null
    }
}

/** hex sha-256 of a utf-8 string (GoFile website-token hash) */
private fun gdSha256Hex(input: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private const val GD_MEGA_API = "https://g.api.mega.co.nz/cs"

// the direct megaup download url hides in the countdown JS of every file page
private val GD_MEGAUP_DL = Regex("""https://download\.megaup\.net/\?url=[^"'\s<>]+""")

// mirror hosts a gdflix "GoFile [Mirrors/Generate/Multiup]" page may carry
private val GD_MIRROR_HOSTS = listOf(
    "gofile", "megaup", "1fichier", "pixeldra", "filemoon", "streamwish", "transfer.it"
)

// ─────────────────────────────────────────────────────────────────────────────────────
// Extractor
// ─────────────────────────────────────────────────────────────────────────────────────

open class GdflixBase : ExtractorApi() {
    override var name = "Gdflix"
    override var mainUrl = "gdflix" // bare brand handle — one registration covers all
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = gdBaseUrl(url)
            val doc = app.get(url).document

            // "Name : <file>" list row drives the quality label
            val fileName = doc.select("ul > li.list-group-item:contains(Name)").text()
                .substringAfter("Name :").trim()
            val qualityToken = gdQualityToken(fileName)

            val emitted = mutableSetOf<String>()

            /**
             * Link name = "Gdflix•<Server>•<quality>" (e.g. Gdflix•Mgt•1080). The
             * quality token is part of the name, so the numeric quality stays
             * Unknown — otherwise the app would append a second "1080p" to the
             * rendered label.
             */
            suspend fun emit(server: String, link: String, headers: Map<String, String> = emptyMap()) {
                if (!link.startsWith("http") || !emitted.add(link)) return
                val label = listOfNotNull(name, server, qualityToken).joinToString("•")
                callback.invoke(
                    newExtractorLink(name, label, link, ExtractorLinkType.VIDEO) {
                        if (headers.isNotEmpty()) this.headers = headers
                    }
                )
            }

            for (anchor in doc.select("a[href]")) {
                val text = anchor.text().trim()
                val link = anchor.attr("href").trim()
                if (link.isBlank()) continue
                val abs = if (link.startsWith("http")) link else "$base$link"

                when {
                    // disabled — re-enable by removing this line
                    text.contains("Instant DL", ignoreCase = true) -> {}

                    // ── DIRECT SERVER [MGT] ─────────────────────────────────────────
                    // new pages: transfer.it/t/<id> (MEGA backed, resolved below);
                    // old pages: the href is the direct file itself
                    text.contains("MGT", ignoreCase = true) ||
                        text.contains("DIRECT SERVER", ignoreCase = true) ||
                        link.contains("transfer.it", ignoreCase = true) -> {
                        if (link.contains("transfer.it", ignoreCase = true)) {
                            mgt(abs)?.let { emit("Mgt", it) }
                        } else {
                            emit("Mgt", abs)
                        }
                    }

                    // ── CLOUD DOWNLOAD [R2] ──────────────────────────────────────────
                    // new pages: fastcdn-dl.pages.dev/?url=<encoded signed r2 url>;
                    // old pages: a signed redirect — follow it to the storage url
                    text.contains("CLOUD DOWNLOAD", ignoreCase = true) -> {
                        val direct = r2FromWrapper(abs) ?: gdResolveFinal(abs)
                        direct?.let { emit("R2", it) }
                    }

                    // ── FAST CLOUD / ZIPDISK landing page ────────────────────────────
                    // the cflare page's download buttons (a.btn — btn-success "Cloud
                    // Resume Download" / btn-danger "Quick Download") end in ".zip"
                    // (optionally "?bytes=<size>"); stripping ".zip" yields the stream.
                    // Spaces must be %20-encoded. Nav/footer links carry no .btn class.
                    text.contains("FAST CLOUD", ignoreCase = true) ||
                        text.contains("ZIPDISK", ignoreCase = true) ||
                        link.contains("/cflare/", ignoreCase = true) -> {
                        runCatching {
                            val page = app.get(abs).document
                            for (a in page.select("a.btn")) {
                                val dlink = a.attr("href").trim()
                                if (!dlink.startsWith("http")) continue
                                val clean = dlink
                                    .replace(Regex("""\.zip(?=\?|$)""", RegexOption.IGNORE_CASE), "")
                                    .replace(" ", "%20")
                                emit("FastCloud", clean)
                            }
                        }
                    }

                    // ── FSL ─────────────────────────────────────────────────────────
                    text.contains("FSL", ignoreCase = true) -> emit("Fsl", abs)

                    // ── PixelDrain (any TLD: .com/.dev/…) ───────────────────────────
                    link.contains("pixeldra", ignoreCase = true) -> {
                        val pid = link.trimEnd('/').substringAfterLast('/')
                        val host = gdBaseUrl(link)
                        if (pid.isNotBlank() && host.startsWith("http")) {
                            emit("Pixle", "$host/api/file/$pid?download")
                        }
                    }

                    // ── GoFile [Mirrors] / [Generate] / [Multiup] ────────────────────
                    // mirror list pages (multiup worker, goflix.sbs, realtime hop).
                    // EVERY mirror section on the page is resolved — gofile, megaup
                    // and 1fichier with the embedded flows below, everything else
                    // through the shared extractor pool.
                    text.contains("GoFile", ignoreCase = true) ||
                        link.contains("gofile", ignoreCase = true) ||
                        link.contains("multiup", ignoreCase = true) ||
                        link.contains("goflix", ignoreCase = true) -> {
                        for (mirror in collectMirrors(abs)) {
                            when {
                                mirror.contains("gofile", ignoreCase = true) -> {
                                    gofile(mirror)?.let { (dl, headers) -> emit("Gofile", dl, headers) }
                                }
                                mirror.contains("megaup", ignoreCase = true) -> {
                                    megaup(mirror)?.let { (dl, headers) -> emit("Megaup", dl, headers) }
                                }
                                mirror.contains("1fichier", ignoreCase = true) -> {
                                    fichier(mirror)?.let { emit("Fichier", it) }
                                }
                                mirror.contains("pixeldra", ignoreCase = true) -> {
                                    val pid = mirror.trimEnd('/').substringAfterLast('/')
                                    val host = gdBaseUrl(mirror)
                                    if (pid.isNotBlank()) emit("Pixle", "$host/api/file/$pid?download")
                                }
                                mirror.contains("transfer.it", ignoreCase = true) -> {
                                    mgt(mirror)?.let { emit("Mgt", it) }
                                }
                                else -> runCatching {
                                    loadExtractor(mirror, url, subtitleCallback = subtitleCallback, callback = callback)
                                }
                            }
                        }
                    }

                    // ── intentionally skipped ────────────────────────────────────────
                    // DRIVEBOT (unreachable host) and Telegram File (webapp that
                    // ad-redirects without a full browser) never yield playable
                    // urls headlessly.
                    text.contains("DRIVEBOT", ignoreCase = true) ||
                        text.contains("Telegram", ignoreCase = true) -> {}
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ── MGT resolver (transfer.it -> MEGA) ──────────────────────────────────────────

    /**
     * transfer.it/t/<id>: the transfer's file list comes from the MEGA api
     * (cs?x=<id>, command f); the biggest file node handle goes into
     * cs/g?x=<id>&n=<node>&fn=… which 302s to a signed userstorage.mega.co.nz
     * url — a plain file with range support.
     */
    private suspend fun mgt(href: String): String? {
        return runCatching {
            val xh = href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() }
                ?: return@runCatching null

            val res = app.post(
                "$GD_MEGA_API?x=$xh",
                headers = mapOf("Content-Type" to "application/json"),
                requestBody = """[{"a":"f","c":1,"r":1}]"""
                    .toRequestBody("application/json".toMediaType())
            )
            val nodes = jacksonObjectMapper().readTree(res.text).get(0)?.get("f")
                ?: return@runCatching null

            var bestH: String? = null
            var bestS = -1L
            for (node in nodes) {
                if (node.get("t")?.asInt(1) != 0) continue // 0 = file, 1 = folder
                val h = node.get("h")?.asText().orEmpty()
                if (h.isBlank()) continue
                val s = node.get("s")?.asLong(0L) ?: 0L
                if (s > bestS) {
                    bestS = s
                    bestH = h
                }
            }
            val node = bestH ?: return@runCatching null

            val red = app.get(
                "$GD_MEGA_API/g?x=$xh&n=$node&fn=video.mkv",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "https://transfer.it/"
                ),
                allowRedirects = false
            )
            val direct = red.headers["Location"] ?: red.headers["location"] ?: return@runCatching null
            if (!direct.startsWith("http") || direct.contains("transfer.it")) return@runCatching null
            direct
        }.getOrNull()
    }

    // ── GoFile resolver (api.gofile.io) ─────────────────────────────────────────────

    /**
     * gofile.io/d/<code>: anonymous account token + website token + contents
     * listing. Returns the direct download/web link and the Cookie header it
     * needs (accountToken).
     */
    private suspend fun gofile(url: String): Pair<String, Map<String, String>>? {
        return runCatching {
            val code = Regex("""/d/([A-Za-z0-9]{4,})""").find(url)?.groupValues?.get(1)
                ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: return@runCatching null

            val token = app.post(
                "https://api.gofile.io/accounts",
                headers = mapOf("Content-Type" to "application/json"),
                json = emptyMap<String, String>(),
                timeout = 60
            ).parsedSafe<Map<String, Any?>>()
                ?.let { (it["data"] as? Map<*, *>)?.get("token") as? String }
                ?: return@runCatching null

            // sha256("<ua>::<lang>::<token>::<4h-bucket>::<salt>")
            val bucket = System.currentTimeMillis() / 1000 / 14400L
            val wt = gdSha256Hex("$USER_AGENT::en-US::$token::$bucket::12af056dacea0b")

            val res = app.get(
                "https://api.gofile.io/contents/$code?page=1&pageSize=100&sortField=name&sortDirection=1",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Authorization" to "Bearer $token",
                    "X-Website-Token" to wt,
                    "X-BL" to "en-US"
                ),
                timeout = 60
            )
            val tree = jacksonObjectMapper().readTree(res.text)
            if (tree.get("status")?.asText() != "ok") return@runCatching null
            val children = tree.get("data")?.get("children") ?: return@runCatching null

            val cookie = mapOf("Cookie" to "accountToken=$token")
            if (children.isObject) {
                children.fields().forEach { (_, child) ->
                    val link = child.get("link")?.asText() ?: return@forEach
                    if (link.startsWith("http")) return@runCatching link to cookie
                }
            }
            null
        }.getOrNull()
    }

    // ── MegaUp resolver (megaup.net -> download.megaup.net) ─────────────────────────

    /**
     * megaup.net/f<id>/<name>: the direct link is already embedded in the page's
     * countdown JS (the display() function rewrites div.download-timer with the
     * anchor) — no waiting needed, a plain regex finds
     * https://download.megaup.net/?url=<blob>. That host answers with a
     * Cloudflare challenge, so the link is warmed through CloudflareKiller with
     * a 1-byte range request and emitted with the solved cookie + the WebView
     * UA (cf_clearance is bound to the UA) + the file page as Referer. When
     * the challenge cannot be solved nothing is emitted (the link would be
     * refused anyway).
     */
    private suspend fun megaup(pageUrl: String): Pair<String, Map<String, String>>? {
        return runCatching {
            val page = app.get(pageUrl).text
            val dl = GD_MEGAUP_DL.find(page)?.value ?: return@runCatching null

            val killer = CloudflareKiller()
            runCatching {
                app.get(
                    dl,
                    interceptor = killer,
                    referer = pageUrl,
                    headers = mapOf("Range" to "bytes=0-0")
                )
            }
            val host = java.net.URI(dl).host
            val cookie = killer.savedCookies[host]
                ?.entries?.joinToString("; ") { "${it.key}=${it.value}" }
                ?.takeIf { it.contains("cf_clearance") } ?: return@runCatching null

            val headers = buildMap {
                put("Cookie", cookie)
                put("Referer", pageUrl)
                (WebViewResolver.webViewUserAgent ?: USER_AGENT).let { put("User-Agent", it) }
            }
            dl to headers
        }.getOrNull()
    }

    // ── 1Fichier resolver ──────────────────────────────────────────────────────────

    /**
     * 1fichier.com/?<id>: the file page holds a form posting the hidden `adz`
     * token to https://<id>.1fichier.com/ whose 302 Location is the direct file.
     * The host hides the form from datacenter IPs, so this either works and
     * returns the Location or nothing is emitted.
     */
    private suspend fun fichier(url: String): String? {
        return runCatching {
            val doc = app.get(url, referer = "https://goflix.sbs/").document

            val form = doc.selectFirst("form[action]") ?: return@runCatching null
            val action = form.attr("abs:action").takeIf { it.startsWith("http") }
                ?: return@runCatching null
            val adz = form.selectFirst("input[name=adz]")?.attr("value")
                ?: return@runCatching null

            val red = app.post(
                action,
                referer = url,
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                requestBody = "adz=${java.net.URLEncoder.encode(adz, "UTF-8")}"
                    .toRequestBody("application/x-www-form-urlencoded".toMediaType()),
                allowRedirects = false
            )
            val location = red.headers["Location"] ?: red.headers["location"]
            location?.takeIf { it.startsWith("http") && it.contains("1fichier") }
        }.getOrNull()
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    /**
     * fastcdn-dl.pages.dev/?url=<urlencoded signed r2 url> -> the decoded direct
     * pub-*.r2.dev url. Old pages put the r2.dev url (or a signed redirect) in
     * the href directly — handled by the caller's fallback. NOTE: the wrapper's
     * encoded param keeps the literal "r2.dev" host, so the param is decoded
     * FIRST and the wrapper itself is never mistaken for the direct url.
     */
    private fun r2FromWrapper(w: String): String? {
        if (!w.startsWith("http")) return null
        val encoded = Regex("""[?&]url=([^&]+)""").find(w)?.groupValues?.get(1)
        if (encoded != null) {
            val decoded = runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
            if (decoded != null && decoded.startsWith("http") &&
                decoded.contains("r2.dev", ignoreCase = true)
            ) return decoded
        }
        // no wrapper param — the url itself may be the signed r2.dev file
        return w.takeIf { it.contains("r2.dev", ignoreCase = true) }
    }

    /**
     * Mirror-list pages behind the GoFile buttons:
     *   validate.multiup2.workers.dev/<hash>        (GoFile [Mirrors])
     *   /realtime/multiup.php?upload=<id> -> goflix.sbs/en/mirror/<hash>  ([Generate])
     *   goflix.sbs/…                                 (old [Multiup])
     * Each section carries its link in a nameHost/link attribute AND in a plain
     * anchor — both are collected (app.get follows the realtime redirect;
     * CloudflareKiller handles goflix). The UseNet /download-fast sections are
     * ad redirects and are filtered out by the host whitelist.
     */
    private suspend fun collectMirrors(link: String): List<String> {
        return runCatching {
            val res = app.get(link, interceptor = CloudflareKiller()).document
            val candidates = res.select("a[href]").map { it.attr("abs:href").ifBlank { it.attr("href") } } +
                res.select("[link]").map { it.attr("link") }
            candidates
                .filter { h -> h.startsWith("http") && GD_MIRROR_HOSTS.any { h.contains(it, ignoreCase = true) } }
                .distinct()
        }.getOrDefault(emptyList())
    }

    /** Follows a redirect chain (max 7 hops) to the final url. */
    private suspend fun gdResolveFinal(startUrl: String): String? {
        var currentUrl = startUrl
        repeat(7) {
            val res = runCatching {
                app.head(currentUrl, allowRedirects = false, timeout = 4000L)
            }.getOrNull() ?: return null
            val location = res.headers["Location"] ?: res.headers["location"]
            if (location.isNullOrEmpty()) return currentUrl
            currentUrl = location
        }
        return currentUrl
    }
}

// single registration — the bare "gdflix" handle covers every subdomain and TLD
class Gdflix : GdflixBase()


// ═══════════════════════════════════════════════════════════════
//  Filepress / FileBee  (merged in from FilepressExtractor.kt)
// ═══════════════════════════════════════════════════════════════

// ═════════════════════════════════════════════════════════════════════════════════════
//  Filepress / FileBee file page extractor
// ═════════════════════════════════════════════════════════════════════════════════════
//
//  Standalone file — adjust only the package line if your plugin uses a different
//  one. Every helper is fp-prefixed so it can live beside other files without
//  redeclaration clashes.
//
//  Platform:
//   * React SPA; every JSON route lives under /api and is not Cloudflare-gated.
//     The page shells themselves are behind the challenge — the api prefix is
//     what makes everything below work.
//   * Active deployment: new6.filepress.lat. filepress.lat, new1–new5 and
//     rt.filepress.lat all 301 there. filebee.live runs the same bundle with
//     the same database (independent mirror). Telegram edge: tgfiles.baby
//     301 -> tgfiles.space.
//
//  API surface used here:
//   GET  /api/file/get/<id>            details: name, downloadOptions,
//                                     alternativeSource, hasTelegramFile …
//   GET  /api/file/telegram/get/<id>   Telegram Vault file details (own id
//                                     space, /telegram/file/<id>)
//   GET  /api/file/video/<id>/         thirdPartyDetails + subtitle_List
//   GET  /api/file/video/<type>/<id>   per-source: streamWish | doodStream |
//                                     streamTape | fileMoon -> embedUrl/filecode
//   GET  /api/file/video/fastCDN/<id>  FASTCDN/RCLOUD -> bhdrive stream code
//   POST /api/file/downlaod/           {id, method, captchaValue, poll:true}
//                                     -> direct url | 24-hex jobId | progress
//   POST /api/file/downlaod2/          {id: jobId, method, captchaValue}
//                                     -> url | url-list | drive id (V2 methods)
//   POST /api/downloads/attempts       cloudR2Downlaod attempt flow
//   POST /api/downloads/attempts/<id>/link   mint the time-limited R2 url
//   GET  /api/service-status           maintenance check (public)
//
//  Naming: the numeric quality is the only quality data given to the app — it
//  appends "1080p"/"4K" to the name itself
//  ("$name ${Qualities.getStringByInt(quality)}", Unknown renders empty), so no
//  resolution is written into the link name. The quality int is derived with the
//  app's getQualityFromName(). SubtitleFile.lang is both the display name and
//  the language code the player uses for auto-selection — only the language
//  string that actually came with the data is passed through.
// ═════════════════════════════════════════════════════════════════════════════════════

// ─────────────────────────────────────────────────────────────────────────────────────
// fp- prefixed helpers (no redeclaration clash when dropped beside other files)
// ─────────────────────────────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
private fun fpBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
        url
    }
}

/**
 * Quality token out of a file name ("1080p", "4k", …) handed to Cloudstream's
 * own getQualityFromName() — the app derives the int and writes the label
 * itself. Names without a resolution return null
 * (getQualityFromName(null) = Qualities.Unknown).
 */
private fun fpQualityToken(str: String?): String? {
    if (str.isNullOrBlank()) return null
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.let { return it }
    return when {
        str.contains("4k", ignoreCase = true) -> "4k"
        str.contains("2160", ignoreCase = true) -> "2160"
        str.contains("1440", ignoreCase = true) -> "1440"
        else -> null
    }
}

// ids and route shapes (mirror the SPA's own regexes)
private val FP_FILE_ID = Regex("""([0-9a-fA-F]{24})""")
private val FP_JOB_ID = Regex("""^[0-9a-fA-F]{24}$""")
private val FP_ATTEMPT_ID = Regex("""^[0-9a-fA-F]{32}$""")
private val FP_MEDIA_EXT = Regex("""\.(mkv|mp4|avi|webm|ts|m3u8)(\?|$)""")

// download method constants (DownloadType enum in the SPA — note the brand-wide
// "downlaod" typo: these exact strings are the API's method names)
private const val M_FAST = "gpixelFastDownload"    // Fast Download   -> googleusercontent
private const val M_R2 = "cloudR2Downlaod"          // Cloud Download  -> R2 (challenge gated)
private const val M_INDEX = "indexDownlaod"        // Direct Download -> url list
private const val M_PUBLIC = "publicDownlaod"     // Direct Download -> drive uc id
private const val M_CLOUD = "cloudDownlaod"        // legacy cloud    -> url list
private const val M_DOTFLIX = "dotFlixDownlaod"   // Instant Download -> dotflix share page
private const val M_TELEGRAM = "telegramDownload" // Telegram bot    -> tgfiles.space

/** one embed source: API segment + fallback embed-url builder */
private class FpSourceType(
    val apiSegment: String,
    val build: (code: String, customDomain: String?) -> String
)

private val FP_SOURCE_TYPES: Map<String, FpSourceType> = mapOf(
    "STREAMWISH" to FpSourceType("streamWish") { code, custom ->
        "${custom ?: "https://embedwish.com"}/e/$code"
    },
    "DOODSTREAM" to FpSourceType("doodStream") { code, _ -> "https://dooood.com/e/$code" },
    "STREAMTAPE" to FpSourceType("streamTape") { code, _ -> "https://streamtape.to/e/$code" },
    "FILEMOON" to FpSourceType("fileMoon") { code, _ -> "https://filemoon.org/$code/embed" }
)

/** result of the initial POST /api/file/downlaod/ call */
private class FpStart(val url: String? = null, val jobId: String? = null)

// ─────────────────────────────────────────────────────────────────────────────────────
// Extractor
// ─────────────────────────────────────────────────────────────────────────────────────

open class FilepressBase : ExtractorApi() {
    override var name = "Filepress"
    override var mainUrl = "filepress"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = fpBaseUrl(url)
            val apiHeaders = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to base,
                "Referer" to "$base/file/"
            )

            val emitted = mutableSetOf<String>()       // link-level dedup
            val resolvedTypes = mutableSetOf<String>() // watch host types already emitted

            /** Emits a link — only the numeric quality is given to the app, it
             *  writes the resolution into the rendered label itself. */
            suspend fun emit(link: String, label: String, quality: Int) {
                if (!link.startsWith("http") || !emitted.add(link)) return
                callback.invoke(
                    newExtractorLink(name, "$name [$label]", link, ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    }
                )
            }

            /** hand an embed / watch page to the shared extractor pool (streamwish,
             *  doodstream, streamtape, filemoon all have built-in extractors) */
            suspend fun emitExtractable(link: String, label: String, quality: Int) {
                if (!link.startsWith("http") || !emitted.add(link)) return
                runCatching {
                    loadExtractor(link, url, subtitleCallback = subtitleCallback, callback = callback)
                }
            }

            // ── 0) confirm-page shortcuts ───────────────────────────────────────────
            // /download/<name>?d=<jobId>&m=<method>  |  ?a=<attemptId>&m=cloudR2Downlaod
            val confirmD = Regex("""[?&]d=([0-9a-fA-F]{24})""").find(url)?.groupValues?.get(1)
            val confirmA = Regex("""[?&]a=([0-9a-fA-F]{32})""").find(url)?.groupValues?.get(1)
            val confirmM = Regex("""[?&]m=([A-Za-z]+)""").find(url)?.groupValues?.get(1)
            if (confirmD != null && confirmM != null) {
                runCatching {
                    val final = pollFinal(base, confirmD, confirmM, apiHeaders) ?: return@runCatching
                    val link = when {
                        final.startsWith("http") -> final
                        confirmM == M_PUBLIC -> "https://drive.google.com/uc?id=$final"
                        else -> return@runCatching
                    }
                    emit(link, "Direct", getQualityFromName(fpQualityToken(url)))
                }
                return
            }
            if (confirmA != null && confirmM == M_R2) {
                runCatching {
                    val link = mintAttemptLink(base, confirmA, apiHeaders)
                    if (link != null) emit(link, "Cloud", getQualityFromName(fpQualityToken(url)))
                }
                return
            }

            val fileId = FP_FILE_ID.find(url)?.groupValues?.get(1) ?: return

            // ── 1) file details: name, quality, downloadOptions, alternativeSource ──
            // Regular drive files answer at /file/get/<id>; Telegram Vault files
            // (the /telegram/file/<id> links) have their own id space and answer
            // at /file/telegram/get/<id> — try the second when the first misses.
            var fileName: String? = null
            val flags = HashMap<String, Boolean>()
            val altSources = mutableListOf<Pair<String, String>>() // NAME -> url
            runCatching {
                val details = app.get("$base/api/file/get/$fileId", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                val data = when {
                    details?.get("status") == true -> details["data"] as? Map<*, *>
                    url.contains("/telegram/") -> {
                        val tg = app.get("$base/api/file/telegram/get/$fileId", headers = apiHeaders)
                            .parsedSafe<Map<String, Any?>>()
                        tg?.get("data") as? Map<*, *>
                    }
                    else -> null
                } ?: return@runCatching
                fileName = (data["name"] ?: data["fileName"]) as? String
                (data["downloadOptions"] as? Map<*, *>)?.forEach { (k, v) ->
                    if (k is String) flags[k] = v == true
                }
                (data["alternativeSource"] as? List<*>)?.forEach { alt ->
                    val m = alt as? Map<*, *> ?: return@forEach
                    val n = ((m["name"] as? String) ?: "").trim().uppercase()
                    val u = (m["url"] as? String).orEmpty().trim()
                    if (n.isNotBlank()) altSources.add(n to u)
                }
            }
            val quality = getQualityFromName(fpQualityToken(fileName))

            // A method is worth calling when its flag is true, or when the flag is
            // unknown (older deployments). A flag that is explicitly false answers
            // METHOD_HIDDEN — skip those without a request.
            fun want(flag: String): Boolean = flags[flag] ?: true

            // ── 2) "Watch Online in High Quality" — iframe embed sources ────────────
            runCatching {
                val watch = app.get("$base/api/file/video/$fileId/", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                if (watch?.get("status") == true) {
                    val wd = watch["data"] as? Map<*, *>
                    // subtitles: only the language string that actually came with
                    // the data is passed through — the player derives the display
                    // name and the language tag from it on its own; for bare urls
                    // the lang may be derived from the file name
                    // (…/<name>.<lang>.vtt)
                    (wd?.get("subtitle_List") as? List<*>)?.forEach { sub ->
                        when (sub) {
                            is Map<*, *> -> {
                                val surl = (sub["url"] ?: sub["file"] ?: sub["link"]) as? String
                                    ?: return@forEach
                                val slang = (sub["lang"] ?: sub["language"] ?: sub["label"]
                                    ?: sub["name"]) as? String
                                subtitleCallback.invoke(newSubtitleFile(slang ?: "", surl))
                            }
                            is String -> if (sub.startsWith("http")) {
                                val fileName = sub.substringBefore('?').substringAfterLast('/')
                                val fromName = fileName.substringBeforeLast('.').substringAfterLast('.')
                                subtitleCallback.invoke(newSubtitleFile(fromName, sub))
                            }
                        }
                    }
                    val sources = wd?.get("thirdPartyDetails") as? List<*> ?: emptyList<Any>()
                    for (src in sources) {
                        val s = src as? Map<*, *> ?: continue
                        resolveWatchSource(base, fileId, apiHeaders, s, quality, url,
                            subtitleCallback, callback, emitted, resolvedTypes)
                    }
                }
            }

            // ── 3) download buttons (each isolated — a failure never blocks the rest)

            // Fast Download -> presigned googleusercontent link
            if (want(M_FAST)) runCatching {
                download(base, apiHeaders, fileId, M_FAST, quality) { link, label -> emit(link, label, quality) }
            }

            // Direct Download (index proxy) -> ip-bound signed token url list
            if (want(M_INDEX)) runCatching {
                download(base, apiHeaders, fileId, M_INDEX, quality) { link, label -> emit(link, label, quality) }
            }

            // Direct Download (google drive) -> https://drive.google.com/uc?id=<driveId>
            if (want(M_PUBLIC)) runCatching {
                download(base, apiHeaders, fileId, M_PUBLIC, quality) { link, label -> emit(link, label, quality) }
            }

            // legacy Cloud Download -> url list
            if (want("cloudDownload")) runCatching {
                download(base, apiHeaders, fileId, M_CLOUD, quality) { link, label -> emit(link, label, quality) }
            }

            // Cloud Download (Cloudflare R2) -> attempt flow. Anonymous calls
            // usually get kind=CHALLENGE (Turnstile) — skipped in that case; the
            // Fast Download link carries the same content anyway.
            if (want("cloudR2Download")) runCatching {
                val attempt = app.post(
                    "$base/api/downloads/attempts",
                    headers = apiHeaders,
                    json = mapOf(
                        "fileId" to fileId,
                        "method" to M_R2,
                        "idempotencyKey" to java.util.UUID.randomUUID().toString()
                    )
                ).parsedSafe<Map<String, Any?>>()
                val ad = attempt?.get("data") as? Map<*, *>
                when (ad?.get("kind") as? String) {
                    "LINK" -> (ad["url"] as? String)?.let { emit(it, "Cloud", quality) }
                    "PREPARING", "AUTHORIZED" -> {
                        val attemptId = ad["attemptId"] as? String ?: return@runCatching
                        var link: String? = null
                        for (i in 0 until 8) {
                            val st = app.get("$base/api/downloads/attempts/$attemptId", headers = apiHeaders)
                                .parsedSafe<Map<String, Any?>>()
                            val sd = st?.get("data") as? Map<*, *>
                            when (sd?.get("kind") as? String) {
                                "LINK" -> { link = sd["url"] as? String; break }
                                "READY" -> { link = mintAttemptLink(base, attemptId, apiHeaders); break }
                                "REFUSED", "FALLBACK", "ABANDONED", "EXPIRED", "CHALLENGE" -> break
                                else -> {}
                            }
                            delay(5000L)
                        }
                        link?.let { emit(it, "Cloud", quality) }
                    }
                    else -> {} // CHALLENGE / REFUSED — nothing usable without a Turnstile token
                }
            }

            // Instant Download -> dotflix share page (Cloudflare Turnstile in a WebView)
            if (want(M_DOTFLIX)) runCatching {
                val start = startJob(base, apiHeaders, fileId, M_DOTFLIX)
                start?.url?.let { share ->
                    resolveDotflix(share)?.let { (link, _) -> emit(link, "Dotflix", quality) }
                }
            }

            // Telegram Download -> tgfiles.space webapp (WebView captures the media url)
            if (want(M_TELEGRAM)) runCatching {
                val start = startJob(base, apiHeaders, fileId, M_TELEGRAM)
                start?.url?.let { tg -> resolveTgfiles(base, tg)?.let { emit(it, "Telegram", quality) } }
            }

            // alternativeSource buttons (StreamWish / DoodStream / StreamTape / FileMoon
            // watch pages + custom href mirrors). Types already emitted by the watch
            // flow above are not repeated.
            for ((type, altUrl) in altSources) {
                if (type == "GOFILE") continue // the SPA skips GoFile mirrors here too
                val method = when (type) {
                    "STREAMWISH" -> "streamWishDownload"
                    "DOODSTREAM" -> "doodStreamDownload"
                    "STREAMTAPE" -> "streamTapeDownload"
                    "FILEMOON" -> "fileMoonDownload"
                    else -> null
                }
                if (method != null) {
                    if (type in resolvedTypes) continue
                    runCatching {
                        startJob(base, apiHeaders, fileId, method)?.url?.let { raw ->
                            // the API answers watch/download landing pages — normalise
                            // them to the embed form the shared extractors understand
                            val embed = raw
                                .replace(Regex("""/d/([a-z0-9]+)""", RegexOption.IGNORE_CASE), "/e/$1")
                                .replace(Regex("""^(https?://[^/]+)/([a-z0-9]{8,})/?$"""), "$1/e/$2")
                            emitExtractable(
                                embed,
                                type.substring(0, 1) + type.substring(1).lowercase(),
                                quality
                            )
                        }
                    }
                } else if (altUrl.startsWith("http")) {
                    // G_WATCHONLINE or any custom mirror with a ready url
                    emitExtractable(altUrl, type.replace('_', ' '), quality)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ── internals ────────────────────────────────────────────────────────────────────

    /**
     * One watch source, exactly how the SPA's getMeVideoFile() resolves it:
     *  FASTCDN / RCLOUD -> direct filecode url, or fastCDN api -> bhdrive stream
     *  embed hosts      -> per-type api -> embedUrl (preferred) or built from filecode
     * The per-type API answers 404/400 for sources this file does not have — that
     * is a normal "skip this source" case, never an error.
     */
    private suspend fun resolveWatchSource(
        base: String,
        fileId: String,
        apiHeaders: Map<String, String>,
        source: Map<*, *>,
        quality: Int,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>,
        resolvedTypes: MutableSet<String>
    ) {
        val type = (source["type"] as? String)?.uppercase() ?: return
        val filecode = (source["filecode"] ?: source["fileCode"]) as? String

        if (type == "FASTCDN" || type == "RCLOUD") {
            // the SPA plays the filecode itself when it already is a full url
            val link = if (!filecode.isNullOrBlank() && filecode.startsWith("http") && filecode.length > 5) {
                filecode
            } else {
                // otherwise the fastCDN api mints a fresh code -> direct bhdrive stream
                runCatching {
                    val r = app.get("$base/api/file/video/fastCDN/$fileId", headers = apiHeaders)
                        .parsedSafe<Map<String, Any?>>()
                    if (r?.get("status") != true) return@runCatching null
                    val code = (r["data"] as? Map<*, *>)?.get("fileCode") as? String
                    if (!code.isNullOrBlank() && code.length > 5) "https://bhdrive.xyz/$code" else null
                }.getOrNull()
            }
            if (link != null && emitted.add(link)) {
                callback.invoke(
                    newExtractorLink(name, "$name [$type]", link, ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    }
                )
            }
            return
        }

        val st = FP_SOURCE_TYPES[type] ?: return
        runCatching {
            val r = app.get("$base/api/file/video/${st.apiSegment}/$fileId", headers = apiHeaders)
                .parsedSafe<Map<String, Any?>>()
            if (r?.get("status") != true) return@runCatching
            val d = r["data"] as? Map<*, *> ?: return@runCatching
            val embedUrl = d["embedUrl"] as? String
            val code = d["filecode"] as? String
            val custom = d["customDomain"] as? String
            val state = d["state"] as? String
            val link = when {
                state == "ready" && !embedUrl.isNullOrBlank() -> embedUrl
                !code.isNullOrBlank() -> st.build(code, custom) // state may be absent
                else -> null
            } ?: return@runCatching
            if (emitted.add(link)) {
                resolvedTypes.add(type)
                runCatching {
                    loadExtractor(link, pageUrl, subtitleCallback = subtitleCallback, callback = callback)
                }
            }
        }
    }

    /**
     * Stage 1 of every download button:
     *   POST /api/file/downlaod/ {id: fileId, method, captchaValue, poll: true}
     * Answers one of: a direct url, a 24-hex job id, or a progress object (a
     * copy job is already running — retry). Returns null when the method is
     * hidden / not found / refused for this file.
     */
    private suspend fun startJob(
        base: String,
        apiHeaders: Map<String, String>,
        fileId: String,
        method: String
    ): FpStart? {
        for (attempt in 0 until 5) {
            val r = app.post(
                "$base/api/file/downlaod/",
                headers = apiHeaders,
                json = mapOf(
                    "id" to fileId,
                    "method" to method,
                    "captchaValue" to "",
                    "poll" to true
                )
            ).parsedSafe<Map<String, Any?>>() ?: return null

            if (r["status"] != true) return null

            when (val data = r["data"]) {
                is String -> when {
                    data.startsWith("http") -> return FpStart(url = data)
                    FP_JOB_ID.matches(data) -> return FpStart(jobId = data)
                    else -> return null
                }
                // progress object {status: pending|downloading|uploading, progress}
                is Map<*, *> -> delay(4000L)
                else -> return null
            }
        }
        return null
    }

    /**
     * Stage 2 for the V2 methods (fast / index / public / cloud):
     *   POST /api/file/downlaod2/ {id: jobId, method, captchaValue}
     * polled until data becomes the final url (or the first entry of a url list).
     */
    private suspend fun pollFinal(
        base: String,
        jobId: String,
        method: String,
        apiHeaders: Map<String, String>
    ): String? {
        for (attempt in 0 until 12) {
            val r = app.post(
                "$base/api/file/downlaod2/",
                headers = apiHeaders,
                json = mapOf("id" to jobId, "method" to method, "captchaValue" to "")
            ).parsedSafe<Map<String, Any?>>() ?: return null
            if (r["status"] != true) return null
            when (val data = r["data"]) {
                is String -> if (data.isNotBlank()) return data
                is List<*> -> data.filterIsInstance<String>().firstOrNull()?.let { return it }
                else -> {}
            }
            delay(5000L)
        }
        return null
    }

    /** full two-stage download for a V2 method, finishing per method type */
    private suspend fun download(
        base: String,
        apiHeaders: Map<String, String>,
        fileId: String,
        method: String,
        quality: Int,
        onEmit: suspend (link: String, label: String) -> Unit
    ) {
        val start = startJob(base, apiHeaders, fileId, method) ?: return
        val label = when (method) {
            M_FAST -> "Fast"
            M_INDEX -> "Index"
            M_PUBLIC -> "Drive"
            else -> "Cloud"
        }
        // some methods answer the final url already at stage 1
        start.url?.let { finishFinal(it, method, label, onEmit); return }
        val jobId = start.jobId ?: return
        val final = pollFinal(base, jobId, method, apiHeaders) ?: return
        finishFinal(final, method, label, onEmit)
    }

    private suspend fun finishFinal(
        final: String,
        method: String,
        label: String,
        onEmit: suspend (link: String, label: String) -> Unit
    ) {
        val link = if (final.startsWith("http")) final
        // drive-uc-id finish: the poll answers the Google Drive file id
        else if (method == M_PUBLIC) "https://drive.google.com/uc?id=$final"
        else return
        onEmit(link, label)
    }

    /** POST /api/downloads/attempts/<id>/link -> the minted time-limited url */
    private suspend fun mintAttemptLink(
        base: String,
        attemptId: String,
        apiHeaders: Map<String, String>
    ): String? {
        val mint = app.post(
            "$base/api/downloads/attempts/$attemptId/link",
            headers = apiHeaders,
            json = emptyMap<String, String>()
        ).parsedSafe<Map<String, Any?>>() ?: return null
        val d = mint["data"] as? Map<*, *>
        return (d?.get("url") ?: mint["url"]) as? String
    }

    // ── WebView helpers (best effort — a failure emits nothing, never throws) ────────

    /**
     * dotFlixDownlaod answers https://<host>.dotflix.<tld>/share/<code>. The share
     * page demands a Cloudflare Turnstile verification, so the verification page
     * runs in a WebView, its session cookie is harvested, and the
     * extract-download api call is replayed with that cookie.
     */
    private suspend fun resolveDotflix(shareUrl: String): Pair<String, String?>? {
        return try {
            val sharingCode = shareUrl.trimEnd('/').substringAfterLast('/')
            val shareHtml = app.get(shareUrl, interceptor = CloudflareKiller()).text
            val verifyUrl = Regex(
                """https://[a-z0-9.-]*dotflix\.[a-z.]+/share/[A-Za-z0-9]{4,16}\b"""
            ).findAll(shareHtml).map { it.value }.firstOrNull { it != shareUrl } ?: return null

            var fileName: String? = null
            runCatching {
                fileName = Regex("""<h1[^>]*>([^<]{5,200})</h1>""")
                    .find(app.get(verifyUrl).text)?.groupValues?.get(1)?.trim()
            }

            val resolver = WebViewResolver(
                interceptUrl = Regex(".^"), // never match — closing via the callback below
                additionalUrls = listOf(Regex("api/extract-download")),
                useOkhttp = false, // keep the challenge inside the real WebView stack
                timeout = 30_000L
            )
            resolver.resolveUsingWebView(verifyUrl, referer = shareUrl) { request ->
                request.url.toString().contains("api/extract-download")
            }

            val verifyHost = java.net.URI(verifyUrl).host
            var cookie: String? = null
            var attempts = 0
            while (cookie.isNullOrBlank() && attempts < 12) {
                delay(500)
                cookie = runCatching {
                    android.webkit.CookieManager.getInstance().getCookie("https://$verifyHost/")
                }.getOrNull()
                attempts++
            }

            val headers = mutableMapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to "https://$verifyHost",
                "Referer" to shareUrl
            )
            cookie?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
            WebViewResolver.webViewUserAgent?.let { headers["User-Agent"] = it }

            val result = app.post(
                "https://$verifyHost/api/extract-download",
                headers = headers,
                json = mapOf("sharingCode" to sharingCode)
            ).parsedSafe<Map<String, Any?>>()

            if (result?.get("success") == true) {
                (result["downloadUrl"] as? String)?.takeIf { it.startsWith("http") }
                    ?.let { it to fileName }
            } else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * telegramDownload answers https://tgfiles.space?start=<token> (cloudflare
     * protected). The WebView runs the webapp and the first video request is
     * captured — nothing is emitted when no media request is seen.
     */
    private suspend fun resolveTgfiles(base: String, tgUrl: String): String? {
        return try {
            val (fixed, extras) = WebViewResolver(
                interceptUrl = FP_MEDIA_EXT,
                useOkhttp = false,
                timeout = 45_000L
            ).resolveUsingWebView(tgUrl, referer = base)
            (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
                ?.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            null
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────
//  Registration — one class per brand is enough.
//
//  Cloudstream matches extractors in two passes (loadExtractor in the library):
//    1. startsWith:  <url-with-scheme-stripped>.startsWith(mainUrl-scheme-stripped)
//    2. fuzzy:       Levenshtein.partialRatio(mainUrl, url) > 80
//  A bare brand handle therefore covers every rotation:
//    "filepress" -> pass 1 matches filepress.lat / filepress.link / any apex TLD,
//                   pass 2 (partialRatio = 100 for any subdomain) matches
//                   new6.filepress.lat, new12.filepress.lat, … any subdomain/TLD.
//  partialRatio("filepress","new6.filepress.lat/…") = 100 while unrelated hosts
//  score ~20 — no false positives.
// ─────────────────────────────────────────────────────────────────────────────────────
class Filepress : FilepressBase()

// FileBee mirrors (filebee.live etc.) run the same app and api — one optional
// class; register only if no other plugin already owns the filebee pattern.
class Filebee : FilepressBase() {
    override var mainUrl = "filebee"
}
