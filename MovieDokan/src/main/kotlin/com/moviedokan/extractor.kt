package com.moviedokan

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import java.net.URI
import java.security.MessageDigest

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
// XCloud     : landing page has NO direct media urls. It only carries the
//              "Generate Direct Download Link" button (second host), a
//              hidden /cgi/ cloudflare helper iframe, a /stream_ page and
//              subtitle links. The generate button opens the server list
//              whose iframe holds the stream and whose Download buttons
//              302 onto the presigned direct files - so the two-step flow
//              is followed and the redirect chain is captured with HEAD.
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
    override var mainUrl = "https://*.filepress.*"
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

class Filepress : FilepressBase()

class FilepressApex : FilepressBase() {
    override var mainUrl = "https://filepress.*"
}

// robust handles: match any subdomain and any TLD the brand rotates onto
class FilepressHandle : FilepressBase() {
    override var mainUrl = "filepress.*"
}

class FileBee : FilepressBase() {
    override var name = "FileBee"
    override var mainUrl = "filebee.*"
}

// ─────────────────────────────────────────────────────────────
// Buzzheavier  (buzzheavier.com/<id>)
// ─────────────────────────────────────────────────────────────

open class BuzzHeavierBase : ExtractorApi() {
    override var name = "Buzzheavier"
    override var mainUrl = "buzzheavier.com"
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

class BuzzHeavier : BuzzHeavierBase()

class BuzzHeavierMirror : BuzzHeavierBase() {
    override var mainUrl = "buzzheavier.*"
}

// ─────────────────────────────────────────────────────────────
// VikingFile  (vikingfile.com/f/<id>, vik1ngf1le.online/f/<id>, ...)
// ─────────────────────────────────────────────────────────────

open class VikingFileBase : ExtractorApi() {
    override var name = "VikingFile"
    override var mainUrl = "vikingfile.com"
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

class VikingFile : VikingFileBase()

class VikingFileMirror : VikingFileBase() {
    override var mainUrl = "vikingfile.*"
}

class VikingFileAlt : VikingFileBase() {
    override var name = "VikingFile"
    override var mainUrl = "vik1ngf1le.*"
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

class GoFile : GoFileBase()

// ─────────────────────────────────────────────────────────────
// XCloud  (xcloud1.space/<id>, new*.xcloud.asia/<id>, xcloud1.sbs/<id> ...)
//
// 2026-12 layout (verified against live page captures):
//   landing:
//     Download [20GBPS] / [Cloud] / [10Gbps] / [GoFile] / [Odin] / [Telegram]
//       -> /redirect/<...> and /redirect/cloud(2)/<token>, each 302s onto the
//          presigned direct file (r2 / wasabi)
//     "Generate Direct Download Link" -> https://<other-host>/<id>?token=...
//     <a href="/stream_<id>">  -> the video player page
//     <a href="/subtitle_<id>?token=.."> -> subtitle file
//     <iframe src="/cgi/<id>" 0x0> -> cloudflare clearance helper, NOT a player
//   stream player page (/stream_<id>):
//     window.__XCLOUD_PLAYER__ = { mediaId, primaryUrl: "/redirect/cloud/..",
//       wasabiUrl: "/redirect/cloud2/..", hlsUrl, extLabel, rawSubs: [...] }
//     <video id="video" src="/redirect/cloud/..">
//     -> the same redirect endpoints; resolve with HEAD and emit.
// ─────────────────────────────────────────────────────────────

open class XCloudBase : ExtractorApi() {
    override var name = "XCloud"
    override var mainUrl = "xcloud1.*"
    override val requiresReferer = false

    companion object {
        private val MEDIA_FILTER = Regex(
            """https?://[^\s"'<>\\]+(\.m3u8|\.mp4|\.mkv|\.webm|\.avi|\.m4v|\.ts)(\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )

        private val STORAGE_FILTER = Regex(
            """https?://[^\s"'<>\\]+(r2\.dev|r2\.cloudflarestorage\.com|googleusercontent\.com|wasabisys\.com)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE
        )

        private val HLS_VAR = Regex("""(?:__HLS_SOURCES|streamSrc|DEFAULT_URL|sourceUrl|videoUrl|fileUrl)\s*[:=]\s*["']([^"']+)["']""")
        private val HLS_ARRAY = Regex("""__HLS_SOURCES\s*=\s*(\[[^\]]*\])""")

        // stream player config: window.__XCLOUD_PLAYER__ = { primaryUrl, wasabiUrl, hlsUrl, ... }
        private val PLAYER_CONFIG = Regex("""__XCLOUD_PLAYER__\s*=\s*\{([\s\S]*?)\};""")
        private val PLAYER_PRIMARY = Regex("""primaryUrl\s*:\s*"([^"]+)"""")
        private val PLAYER_WASABI = Regex("""wasabiUrl\s*:\s*"([^"]+)"""")
        private val PLAYER_HLS = Regex("""hlsUrl\s*:\s*"([^"]+)""")
        private val VIDEO_SRC = Regex("""<video[^>]*\ssrc="([^"]+)"""")

        // ads, site chrome and the cloudflare helper iframe: never crawl these
        private val SKIP_FILTER = Regex(
            """(facebook|twitter|telegram|t\.me|discord|youtube|google\.com/search|mailto:|tel:|\.css|\.js|\.png|\.jpg|\.svg|\.ico|\.woff|valueformoney|redir\d?\.php|/dmca|/register|/login|/admin|/cdn-cgi|/cgi/|tutorial)""",
            RegexOption.IGNORE_CASE
        )
    }

    /** GET with the cloudflare solver first; returns (body, final url) for the jsoup base */
    private suspend fun fetchPage(url: String, referer: String?): Pair<String, String>? {
        return runCatching {
            val res = app.get(url, referer = referer, interceptor = CloudflareKiller(), timeout = 60)
            Pair(res.text, res.url.takeIf { it.startsWith("http") } ?: url)
        }.getOrElse {
            runCatching {
                val res = app.get(url, referer = referer, timeout = 60)
                Pair(res.text, res.url.takeIf { it.startsWith("http") } ?: url)
            }.getOrNull()
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val (html, finalUrl) = fetchPage(url, referer) ?: return
            val doc = org.jsoup.Jsoup.parse(html, finalUrl)

            // subtitle button of the landing page
            doc.select("a[href*=subtitle]").firstOrNull()?.attr("abs:href")
                ?.takeIf { it.startsWith("http") }
                ?.let { runCatching { subtitleCallback.invoke(newSubtitleFile("Subtitle", it)) } }

            // raw scan of the landing itself
            emitFoundUrls(html, "XCloud", finalUrl, callback, onlyStorage = false)

            // some deployments embed the player config directly in the landing
            emitPlayerLinks(html, finalUrl, callback)

            // every download-ish action of one page (buttons + mirror links)
            suspend fun crawlActions(page: org.jsoup.nodes.Document, pageUrl: String, budget: Int) {
                page.select("a[href]").mapNotNull { a ->
                    val rawHref = a.attr("href")
                    if (rawHref.isBlank() || rawHref.startsWith("#")) return@mapNotNull null
                    val href = a.attr("abs:href").takeIf { it.startsWith("http") } ?: return@mapNotNull null
                    val text = a.text().trim()
                    val actionable = text.contains("Download", true) ||
                        href.contains("/redirect/", true) ||
                        href.contains("/apis/", true) ||
                        href.contains("download", true) ||
                        href.contains("/stream_", true) ||
                        href.contains("/preview_", true)
                    if (!actionable || SKIP_FILTER.containsMatchIn(href)) return@mapNotNull null
                    href to text
                }.distinctBy { it.first }
                    .take(budget)
                    .forEach { (href, text) ->
                        runCatching {
                            when {
                                // redirect-style buttons: capture the chain target with
                                // HEAD (never downloads the file itself)
                                href.contains("/redirect/", true) || href.contains("/apis/", true) ->
                                    resolveDirect(href, pageUrl, text, callback)

                                // the video player page: parse __XCLOUD_PLAYER__
                                href.contains("/stream_", true) || href.contains("/preview_", true) -> {
                                    val res = app.get(href, referer = pageUrl, timeout = 60)
                                    val resUrl = res.url.takeIf { it.startsWith("http") } ?: href
                                    emitPlayerLinks(res.text, resUrl, callback)
                                    emitFoundUrls(res.text, "XCloud Stream", resUrl, callback, onlyStorage = false)
                                }

                                // generic actions: XHR like the page does
                                else -> {
                                    val res = app.get(
                                        href,
                                        headers = mapOf(
                                            "X-Requested-With" to "XMLHttpRequest",
                                            "Accept" to "application/json, text/plain, */*"
                                        ),
                                        referer = pageUrl,
                                        timeout = 60
                                    )
                                    emitFoundUrls(res.text, "XCloud ${text.ifBlank { "Link" }}".trim(), pageUrl, callback, onlyStorage = false)
                                }
                            }
                        }
                    }
            }

            // 1) landing actions (mirror buttons hidden in aiPlayerBlock, stream page)
            crawlActions(doc, finalUrl, 6)

            // 2) two-step flow: "Generate Direct Download Link" opens the server list
            val generateUrl = doc.select("a[href]").firstOrNull {
                it.text().contains("Generate Direct Download", ignoreCase = true) &&
                    it.attr("abs:href").startsWith("http")
            }?.attr("abs:href")

            if (generateUrl != null) {
                runCatching {
                    val (listHtml, listUrl) = fetchPage(generateUrl, finalUrl) ?: return@runCatching
                    val listDoc = org.jsoup.Jsoup.parse(listHtml, listUrl)

                    emitFoundUrls(listHtml, "XCloud", listUrl, callback, onlyStorage = false)

                    // streaming iframe of the server list
                    listDoc.select("iframe[src]").map { it.attr("abs:src") }
                        .filter { it.startsWith("http") && !SKIP_FILTER.containsMatchIn(it) }
                        .distinct()
                        .take(2)
                        .forEach { iframe ->
                            runCatching {
                                val ires = app.get(iframe, referer = listUrl, timeout = 60)
                                emitPlayerLinks(ires.text, ires.url.takeIf { it.startsWith("http") } ?: iframe, callback)
                                emitFoundUrls(ires.text, "XCloud Stream", listUrl, callback, onlyStorage = false)
                            }
                        }

                    crawlActions(listDoc, listUrl, 6)
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /**
     * Video player page (/stream_<id>): the config block is
     *   window.__XCLOUD_PLAYER__ = { mediaId, primaryUrl: "/redirect/cloud/..",
     *     wasabiUrl: "/redirect/cloud2/..", hlsUrl, extLabel, rawSubs: [...] }
     *   <video id="video" src="/redirect/cloud/..">
     * The redirect paths 302 onto the presigned direct files. Every value is
     * resolved with HEAD and emitted; the raw redirect url is emitted as-is
     * when the chain cannot be captured, so playback can still follow it.
     */
    private suspend fun emitPlayerLinks(html: String, pageUrl: String, callback: (ExtractorLink) -> Unit) {
        val un = html.replace("\\/", "/")
        val block = PLAYER_CONFIG.find(un)?.groupValues?.get(1) ?: un

        val videoSrc = VIDEO_SRC.find(un)?.groupValues?.get(1)
        val targets = listOfNotNull(
            PLAYER_PRIMARY.find(block)?.groupValues?.get(1)?.let { Triple("Cloud", it, false) },
            PLAYER_WASABI.find(block)?.groupValues?.get(1)?.let { Triple("20GBPS", it, false) },
            PLAYER_HLS.find(block)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.let { Triple("HLS", it, true) },
            videoSrc?.let { Triple("Direct", it, false) }
        )
            .map { (label, path, hls) -> Triple(label, absolutePath(path, pageUrl), hls) }
            .filter { (_, url, _) -> url.startsWith("http") && !SKIP_FILTER.containsMatchIn(url) }
            .distinctBy { it.second }

        for ((label, path, hls) in targets) {
            runCatching {
                val target = runCatching { resolveFinalUrl(path, pageUrl) }.getOrNull() ?: path
                val linkType = if (hls || target.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback.invoke(
                    newExtractorLink("XCloud [$label]", "XCloud [$label]", target, linkType) {
                        this.quality = getIndexQuality(target)
                        this.headers = mapOf("Referer" to pageUrl)
                    }
                )
            }
        }
    }

    /** resolve a relative player path ("/redirect/cloud/..") against the page url */
    private fun absolutePath(path: String, baseUrl: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("/") -> getBaseUrl(baseUrl) + path
        else -> baseUrl.trimEnd('/') + "/" + path
    }

    /**
     * Follow a button's redirect chain with HEAD (presigned GET signatures
     * reject HEAD, but the final hop is only inspected for its Location, so
     * the url is captured without actually downloading anything) and emit it.
     * When the target is a page instead, fall back to scanning it.
     */
    private suspend fun resolveDirect(
        href: String,
        referer: String,
        text: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val target = runCatching { resolveFinalUrl(href, referer) }.getOrNull() ?: href

        val bracket = text.substringAfter('[').substringBefore(']').trim()
        val label = when {
            bracket.isNotBlank() -> "XCloud [$bracket]"
            text.isNotBlank() && text.length <= 24 -> "XCloud ${text.trim()}"
            else -> "XCloud Direct"
        }

        if (MEDIA_FILTER.containsMatchIn(target) || STORAGE_FILTER.containsMatchIn(target)) {
            callback.invoke(
                newExtractorLink(label, label, target, ExtractorLinkType.VIDEO) {
                    this.quality = getIndexQuality(target)
                    this.headers = mapOf("Referer" to referer)
                }
            )
            return
        }

        // the action landed on a page (older deployments) - scan it
        runCatching {
            val body = app.get(href, referer = referer, timeout = 60).text
            emitFoundUrls(body, label, referer, callback, onlyStorage = false)
        }
    }

    /** pull every playable url out of a page (player vars, tags and raw links) */
    private suspend fun emitFoundUrls(
        html: String,
        label: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        onlyStorage: Boolean
    ) {
        val found = linkedSetOf<String>()

        // player js variables
        HLS_VAR.findAll(html).forEach { found.add(it.groupValues[1]) }
        // quality-labeled hls arrays
        HLS_ARRAY.findAll(html).forEach { m ->
            Regex(""""url"\s*:\s*"([^"]+)"""").findAll(m.groupValues[1]).forEach {
                found.add(it.groupValues[1])
            }
        }
        // <video>/<source> tags
        Regex("""<(?:video|source)[^>]+(?:src|data-src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { found.add(it.groupValues[1]) }
        // raw media + storage urls
        if (!onlyStorage) MEDIA_FILTER.findAll(html).forEach { found.add(it.value) }
        STORAGE_FILTER.findAll(html).forEach { found.add(it.value) }

        for (raw in found) {
            val link = raw
                .replace("&amp;", "&")
                .replace("&#038;", "&")
                .replace("\\u0026", "&")
                .trim()
            if (!link.startsWith("http") || link.length < 12) continue
            val isMedia = MEDIA_FILTER.containsMatchIn(link) || STORAGE_FILTER.containsMatchIn(link)
            if (!isMedia) continue

            callback.invoke(
                newExtractorLink(label, label, link, ExtractorLinkType.VIDEO) {
                    this.quality = getIndexQuality(link)
                    this.headers = mapOf("Referer" to referer)
                }
            )
        }
    }
}

class XCloud : XCloudBase()

class XCloudMirror : XCloudBase() {
    override var mainUrl = "*.xcloud.*"
}
