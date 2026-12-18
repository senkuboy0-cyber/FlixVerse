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
// Filepress / FileBee  (filepress.lat, filepress.link, filebee.live, ...)
// ─────────────────────────────────────────────────────────────

open class FilepressBase : ExtractorApi() {
    override var name = "Filepress"
    override var mainUrl = "filepress"
    override val requiresReferer = false

    companion object {
        // the platform's SPA refuses anything that is not a 24 char id
        private val FILE_ID_REGEX = Regex("""([0-9a-fA-F]{24})""")

        private val MEDIA_EXT = Regex(
            """\.(mkv|mp4|avi|webm|m4v|ts|m3u8)(\?[^"'\s<>]*)?$""",
            RegexOption.IGNORE_CASE
        )

    }

    /** page + api headers for one deployment */
    private fun apiHeaders(base: String, fileId: String): Map<String, String> = mapOf(
        "Accept" to "application/json, text/plain, */*",
        "Origin" to base,
        "Referer" to "$base/file/$fileId"
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val fileId = FILE_ID_REGEX.find(url)?.groupValues?.get(1) ?: return
            var base = getBaseUrl(url)

            // first contact must clear Cloudflare, the clearance cookies are kept
            // by the shared cookie jar for the follow-up api calls
            val cf = CloudflareKiller()
            var pageHtml: String? = null
            runCatching {
                val res = app.get(url, referer = referer, interceptor = cf, timeout = 60)
                pageHtml = res.text
                res.url.takeIf { it.startsWith("http") }?.let { base = getBaseUrl(it) }
            }.getOrNull() ?: runCatching {
                pageHtml = app.get(url, referer = referer, timeout = 60).text
            }

            val headers = apiHeaders(base, fileId)

            // file name for the quality tag
            var fileName: String? = null
            runCatching {
                val details = app.get("$base/api/file/get/$fileId", headers = headers, timeout = 60)
                    .parsedSafe<Map<String, Any?>>()
                val data = details?.get("data") as? Map<*, *>
                fileName = ((data?.get("name") ?: data?.get("fileName")) as? String)
                    ?.takeIf { it.isNotBlank() }
            }

            var emitted = false

            // 1) watch online - strictly server-gated: sources only exist when the
            //    server prepared the watch stream, otherwise nothing is emitted
            runCatching {
                val details = app.get("$base/file/video/$fileId/", headers = headers, timeout = 60)
                    .parsedSafe<Map<String, Any?>>()
                if (details?.get("status") == true) {
                    val data = details["data"] as? Map<*, *>
                    val name = (data?.get("name") as? String)?.takeIf { it.isNotBlank() } ?: fileName
                    val sources = data?.get("thirdPartyDetails") as? List<*> ?: emptyList<Any>()
                    val seen = mutableSetOf<String>()
                    for (i in 0 until minOf(4, sources.size)) {
                        val source = sources[i] as? Map<*, *> ?: continue
                        val link = resolveWatchSource(base, fileId, i, source, headers) ?: continue
                        if (seen.add(link)) {
                            emit("Filepress [Online]", link, name, callback)
                            emitted = true
                        }
                    }
                }
            }

            // 2) fast download (gpixelFastDownload) - two-stage job with polling:
            //    stage 1 POST /api/file/downlaod/ -> 24 hex job id (or a running job)
            //    stage 2 POST /api/file/downlaod2/ -> the direct link once the
            //    server-side copy finished. A single immediate call usually lands
            //    mid-job, hence the retry loops.
            runCatching {
                var jobId: String? = null

                for (attempt in 0 until 5) {
                    val init = app.post(
                        "$base/api/file/downlaod/",
                        headers = headers,
                        json = mapOf("id" to fileId, "method" to "gpixelFastDownload", "captchaValue" to ""),
                        timeout = 60
                    ).parsedSafe<Map<String, Any?>>()

                    // a hard refusal ("err":"FAST_UNAVAILABLE" / "DOWNLOAD_FAILED")
                    // will never change, do not spin on it
                    if (init?.get("err") != null) break

                    val data = init?.takeIf { it["status"] == true }?.get("data")
                    if (data is String) {
                        if (data.startsWith("http")) {
                            emit("Filepress", data, fileName, callback)
                            return
                        }
                        if (data.matches(Regex("^[0-9a-f]{24}$"))) {
                            jobId = data
                            break
                        }
                        break // unexpected answer -> do not spin on it
                    }
                    // data can also be a pending object ({"status":"pending","progress":0});
                    // keep polling, the server-side copy usually finishes within a few tries
                    delay(4000)
                }

                // MUST only abandon the fast-download block. A bare `return` here used to
                // exit getUrl entirely and skip the dotFlix / telegram methods below -
                // the only ones that work for many files.
                val job = jobId ?: return@runCatching

                for (attempt in 0 until 8) {
                    val result = app.post(
                        "$base/api/file/downlaod2/",
                        headers = headers,
                        json = mapOf("id" to job, "method" to "gpixelFastDownload", "captchaValue" to ""),
                        timeout = 60
                    ).parsedSafe<Map<String, Any?>>()

                    val link = result?.takeIf { it["status"] == true }
                        ?.let { it["data"] as? String }
                        ?.takeIf { it.startsWith("http") }

                    if (link != null) {
                        emit("Filepress", link, fileName, callback)
                        return
                    }
                    delay(5000)
                }
            }

            // 3) remaining methods - the server answers "Method Not Found" /
            //    status:false when the file does not have them
            for (method in listOf("dotFlixDownlaod", "telegramDownload")) {
                if (emitted && method == "telegramDownload") continue
                val response = runCatching {
                    app.post(
                        "$base/api/file/downlaod/",
                        headers = headers,
                        json = mapOf("id" to fileId, "method" to method, "captchaValue" to ""),
                        timeout = 60
                    ).parsedSafe<Map<String, Any?>>()
                }.getOrNull() ?: continue

                if (response["status"] != true) continue
                val link = (response["data"] as? String)?.takeIf { it.startsWith("http") } ?: continue

                when {
                    // dotFlixDownlaod -> https://new3.dotflix.shop/share/<code> (Turnstile page)
                    link.contains("dotflix", true) -> {
                        val resolved = resolveDotflix(link)
                        if (resolved != null) {
                            emit("Filepress", resolved.first, resolved.second ?: fileName, callback)
                            return
                        }
                    }
                    // telegramDownload -> https://tgfiles.space?start=<token> (cloudflare)
                    link.contains("tgfiles", true) -> {
                        val resolved = resolveThroughWebView(link, "https://$base/")
                        if (resolved != null) {
                            emit("Filepress", resolved, fileName, callback)
                            return
                        }
                    }
                    // any other method that hands out a direct link
                    else -> {
                        emit("Filepress", link, fileName, callback)
                        return
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    private suspend fun emit(
        label: String,
        link: String,
        fileName: String?,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink(label, label, link, ExtractorLinkType.VIDEO) {
                this.quality = getIndexQuality(fileName ?: link)
            }
        )
    }

    /**
     * One watch source. FASTCDN / RCLOUD entries with a file code stream through
     * the telegram-backed CDN; every other type goes through the per-index API.
     */
    private suspend fun resolveWatchSource(
        base: String,
        fileId: String,
        index: Int,
        source: Map<*, *>,
        headers: Map<String, String>
    ): String? {
        val type = source["type"] as? String
        val filecode = (source["filecode"] ?: source["fileCode"]) as? String

        if ((type == "FASTCDN" || type == "RCLOUD") && !filecode.isNullOrBlank() && filecode.length > 5) {
            if (filecode.startsWith("http")) return filecode
        }

        runCatching {
            val res = app.get("$base/file/video/$index/$fileId", headers = headers, timeout = 60)
                .parsedSafe<Map<String, Any?>>()
            if (res?.get("status") == true) {
                val link = (res["data"] as? Map<*, *>)?.get("url") as? String
                if (link != null && link.startsWith("http")) return link
            }
        }

        runCatching {
            val res = app.get("$base/file/video/fastCDN/$fileId", headers = headers, timeout = 60)
                .parsedSafe<Map<String, Any?>>()
            val code = (res?.get("data") as? Map<*, *>)?.get("fileCode") as? String
            if (!code.isNullOrBlank() && code.length > 5) return "https://bhdrive.xyz/$code"
        }

        return null
    }

    /**
     * dotFlixDownlaod returns https://new3.dotflix.shop/share/<code>. The share page
     * needs a Cloudflare Turnstile verification before POST /api/extract-download
     * returns the real downloadUrl, so the page is run in a WebView and its session
     * cookie is reused for the API call.
     */
    private suspend fun resolveDotflix(shareUrl: String): Pair<String, String?>? {
        return try {
            val sharingCode = shareUrl.trimEnd('/').substringAfterLast('/')

            val shareHtml = app.get(shareUrl, interceptor = CloudflareKiller(), timeout = 60).text
            val verifyUrl = Regex("""https://[a-z0-9.-]*dotflix\.[a-z.]+/share/[A-Za-z0-9]{4,16}\b""")
                .findAll(shareHtml).map { it.value }.firstOrNull { it != shareUrl } ?: return null

            var fileName: String? = null
            runCatching {
                fileName = Regex("""<h1[^>]*>([^<]{5,200})</h1>""")
                    .find(app.get(verifyUrl, timeout = 60).text)?.groupValues?.get(1)?.trim()
            }

            WebViewResolver(
                interceptUrl = Regex("""api/extract-download"""),
                useOkhttp = false,
                timeout = 30_000L
            ).resolveUsingWebView(verifyUrl, referer = shareUrl)

            val verifyHost = URI(verifyUrl).host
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
                json = mapOf("sharingCode" to sharingCode),
                timeout = 60
            ).parsedSafe<Map<String, Any?>>()

            if (result?.get("success") == true) {
                (result["downloadUrl"] as? String)?.takeIf { it.startsWith("http") }?.let { it to fileName }
            } else null
        } catch (_: Exception) {
            null
        }
    }

    /** let a WebView pass the protection and capture the first media request */
    private suspend fun resolveThroughWebView(pageUrl: String, referer: String?): String? {
        return try {
            val (fixed, extras) = WebViewResolver(
                interceptUrl = MEDIA_EXT,
                useOkhttp = false,
                timeout = 45_000L
            ).resolveUsingWebView(pageUrl, referer = referer)
            (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
                ?.takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }
}

// FileBee runs the same SPA platform; one open base per family is all the
// plugin registers — loadExtractor routes every domain of the family here
// (startsWith on bare domains, fuzzy>80 on subdomain mirrors).
open class FileBeeBase : FilepressBase() {
    override var name = "FileBee"
    override var mainUrl = "filebee"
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
// GDFlix  (new12.gdflix.io, gdflix.vip, gdflix.net, ...; the old fastdokan
// tickets hand out gdlink.dev urls that 302 onto the rotating deployment)
// Buttons: DIRECT SERVER [MGT], FAST CLOUD / ZIPDISK (+ .zip trim),
// CLOUD DOWNLOAD (R2), PixelDrain, GoFile, FSL
// ─────────────────────────────────────────────────────────────

open class GdflixBase : ExtractorApi() {
    override var name = "Gdflix"
    override var mainUrl = "gdflix"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        runCatching {
            extractGdflixLinks(url, app.get(url).document, subtitleCallback, callback)
        }
    }
}

private suspend fun extractGdflixLinks(
    url: String,
    doc: Document,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val base = getBaseUrl(url)
    val fileName = doc.select("ul > li.list-group-item:contains(Name)").text()
        .substringAfter("Name : ").trim()
    val quality = getIndexQuality(fileName)

    // skip exact duplicates (the same anchor can match two selectors below)
    val emitted = mutableSetOf<String>()

    suspend fun emit(link: String, server: String) {
        if (!emitted.add("$server|$link")) return
        callback.invoke(
            newExtractorLink("Gdflix", "Gdflix [$server]", link, ExtractorLinkType.VIDEO) {
                this.quality = quality
                this.headers = mapOf("Referer" to base)
            }
        )
    }

    for (anchor in doc.select("a[href]")) {
        val text = anchor.text().trim()
        val link = anchor.attr("href").trim()
        if (link.isBlank() || text.isBlank()) continue
        val abs = if (link.startsWith("http")) link else "$base$link"

        when {
            // direct file link (the file name with extension is part of the path)
            text.contains("DIRECT SERVER", ignoreCase = true) -> emit(abs, "mgt")

            // signed R2 redirect - resolve it to the real storage url
            text.contains("CLOUD DOWNLOAD", ignoreCase = true) -> {
                emit(resolveFinalUrl(abs) ?: abs, "r2")
            }

            // FAST CLOUD / ZIPDISK landing page -> the real link ends in ".zip"
            // (optionally followed by "?bytes=<size>"); stripping ".zip" yields the stream
            text.contains("FAST CLOUD", ignoreCase = true) ||
                text.contains("ZIPDISK", ignoreCase = true) ||
                abs.contains("/cflare/", ignoreCase = true) -> {
                runCatching {
                    val page = app.get(abs).document
                    for (a in page.select("a.btn-success, div.card-body a")) {
                        val dlink = a.attr("href").trim()
                            .replace(Regex("""\.zip(?=\?|$)""", RegexOption.IGNORE_CASE), "")
                        if (dlink.startsWith("http")) emit(dlink.replace(" ", "%20"), "fast cloud")
                    }
                }
            }

            text.contains("FSL", ignoreCase = true) -> emit(abs, "fsl")

            // pixeldrain.com / pixeldrain.dev /u/<id> -> the download API lives on the same host
            link.contains("pixeldra", ignoreCase = true) -> {
                val pid = link.trimEnd('/').substringAfterLast('/')
                val host = getBaseUrl(link)
                if (pid.isNotBlank() && host.startsWith("http")) {
                    emit("$host/api/file/$pid?download", "pixeldrain")
                }
            }

            // GoFile mirrors -> registered extractors
            text.contains("GoFile", ignoreCase = true) || link.contains("gofile", ignoreCase = true) -> {
                runCatching { loadExtractor(abs, url, subtitleCallback, callback) }
            }
        }
    }

    // legacy CF backup routes (only exist when the server keeps the file there)
    runCatching {
        val wfileUrl = url.replace("/file/", "/wfile/")
        listOf("1", "2").forEach { t ->
            val results = runCatching {
                app.get("$wfileUrl?type=$t").document
                    .select("a.btn-success").map { it.attr("href").trim() }
            }.getOrDefault(emptyList())
            for (source in results) {
                val resolved = resolveFinalUrl(source) ?: continue
                emit(resolved, "cf backup")
            }
        }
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

