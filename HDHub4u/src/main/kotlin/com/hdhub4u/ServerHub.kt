package com.hdhub4u

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay

// ─────────────────────────────────────────────────────────────
// MultiCloudLinks  (new3.multicloudlinks.com/view/<code>)
// Every mirror button on the view page is resolved separately:
//   Watch Online        -> /watch/<code> page embeds streamSrc (streamSrc1/2)
//   Instant Download    -> reqinstant...&api=1 -> {"finalUrl"} -> googleusercontent link
//   Turbo Download (R2) -> multidownload signed url, 302s to itself +action=download
//   GDbazar Mirror      -> gdbazar /watch/<code> page -> __gdWcUrl r2u stream
//   GDFlix Mirror       -> GDFlix file page -> its own extractor (short titles)
//   VikingFile Mirror   -> Turnstile-protected, WebView captures the media request
//   Pixeldrain Mirror   -> 302 to pixeldrain.com/u/<id> -> /api/file/<id>?download
//   FilePress Mirror    -> filebee 301-hops to the current deployment -> Filepress extractor
// Link name format: "Multicloudlinks [source] [quality]"
// ─────────────────────────────────────────────────────────────

open class MultiCloudLinksBase : ExtractorApi() {
    override var name = "Multicloudlinks"
    override var mainUrl = "multicloudlinks"
    override val requiresReferer = false

    companion object {
        // Watch page: var/const streamSrc1 = "https://dr1.multidownload.click/d/<id>?...&action=watch"
        // (the variable is numbered - streamSrc1, streamSrc2, ... - the plain name
        // regex misses every one of them)
        private val STREAM_SRC_REGEX = Regex("""streamSrc\w*\s*=\s*["']([^"']+)["']""")

        // Instant download page: <a href="https://video-downloads.googleusercontent.com/..." class="btn-download">
        private val DRIVE_SERVE_REGEX =
            Regex("""href=["'](https://[a-z0-9.-]*googleusercontent\.com/[^"']+)["']""", RegexOption.IGNORE_CASE)

        private val FILE_EXT_REGEX = Regex("""\.(mkv|mp4|avi|webm|ogg|ts)(\?|$)""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // Directly opened /watch/<code> page (no mirror buttons) -> just grab streamSrc
            if (url.contains("/watch/")) {
                val doc = app.get(url).document
                val fname = doc.title().substringBefore(" - ").trim()
                STREAM_SRC_REGEX.find(doc.outerHtml())?.groupValues?.get(1)?.let { link ->
                    callback.invoke(
                        newExtractorLink(
                            "Multicloudlinks",
                            "Multicloudlinks [watch]",
                            link,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.quality = getIndexQuality(fname)
                        }
                    )
                }
                return
            }

            val doc = app.get(url).document

            val fileName = doc.selectFirst("div.file-icon-name")?.attr("title")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: doc.title().substringBefore(" -").trim()
            val quality = getIndexQuality(fileName)

            suspend fun emit(link: String, server: String) {
                callback.invoke(
                    newExtractorLink(
                        "Multicloudlinks",
                        "Multicloudlinks [$server]",
                        link,
                        ExtractorLinkType.VIDEO
                    ) {
                        this.quality = quality
                    }
                )
            }

            val buttons = doc.select("a.premium-btn").mapNotNull { a ->
                val href = a.attr("abs:href").ifBlank { a.attr("href") }
                val text = a.selectFirst(".btn-text-wrapper")?.text()?.trim().orEmpty()
                if (href.isBlank()) null else text to href
            }

            for ((text, link) in buttons) {
                when {
                    text.contains("Watch Online", ignoreCase = true) || link.contains("/watch/") ->
                        resolveWatch(link) { emit(it, "watch") }

                    text.contains("Instant", ignoreCase = true) || link.contains("reqinstant.") ->
                        resolveInstant(link) { emit(it, "instant") }

                    // signed url that 302-redirects to itself with &action=download (direct file)
                    text.contains("Turbo", ignoreCase = true) || link.contains("multidownload.") ->
                        emit(link, "turbo r2")

                    text.contains("GDbazar", ignoreCase = true) || link.contains("gdbazar.") ->
                        resolveGdbazar(link) { emit(it, "gdbazar") }

                    text.contains("GDFlix", ignoreCase = true) || link.contains("gdflix.") ->
                        Gdflix().getUrl(link, url, subtitleCallback, callback)

                    text.contains("Viking", ignoreCase = true) || link.contains("viking.") ->
                        resolveViking(link) { emit(it, "viking") }

                    text.contains("Pixeldrain", ignoreCase = true) || link.contains("pixeldra.") ->
                        resolvePixeldrain(link) { emit(it, "pixeldrain") }

                    text.contains("FilePress", ignoreCase = true) ||
                        link.contains("filebee.") || link.contains("filepress.") ->
                        resolveFilePress(link, subtitleCallback, callback)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private suspend fun resolveWatch(link: String, emit: suspend (String) -> Unit) {
        runCatching {
            STREAM_SRC_REGEX.find(app.get(link).text)?.groupValues?.get(1)?.let { emit(it) }
        }
    }

    /**
     * reqinstant.../?eid=..&exp=..&token=.. - the page's own JS adds api=1 and receives
     * {"success":true,"finalUrl":...}; the finalUrl page embeds the (presigned) Google
     * Drive serve link in the btn-download anchor.
     */
    private suspend fun resolveInstant(link: String, emit: suspend (String) -> Unit) {
        runCatching {
            val apiUrl = link + if (link.contains("?")) "&api=1" else "?api=1"
            val json = app.get(apiUrl).parsedSafe<Map<String, Any?>>() ?: return
            if (json["success"] != true) return
            val finalUrl = (json["finalUrl"] as? String)?.takeIf { it.startsWith("http") } ?: return

            val dlHtml = app.get(finalUrl).text
            DRIVE_SERVE_REGEX.find(dlHtml)?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.let { emit(it) }
        }
    }

    /**
     * gdbazar /file/<code> -> the watch player page (/watch/<code>) whose
     * Artplayer config holds the direct stream:
     *   url: window.__gdWcUrl || "https:\/\/r2u.gdbazar.live\/d\/<id>?...&action=watch"
     * The r2u url 302s onto a signed R2 file (video/mp4, range support).
     */
    private suspend fun resolveGdbazar(link: String, emit: suspend (String) -> Unit) {
        runCatching {
            gdbazarStreamUrl(link)?.let { emit(it) }
        }
    }

    /**
     * viking.multicloudlinks.com 302-hops to vikingfile.com/f/<id>. The file page renders
     * a Turnstile widget; once solved its JS assigns the returned direct link to
     * <video>.src - loading the page in a WebView and catching the media request yields
     * the direct url. Nothing is emitted when the WebView sees no media request.
     */
    private suspend fun resolveViking(link: String, emit: suspend (String) -> Unit) {
        runCatching {
            val filePage = resolveFinalUrl(link) ?: return

            val (fixed, extras) = WebViewResolver(
                interceptUrl = FILE_EXT_REGEX,
                useOkhttp = false, // media requests must be seen by the WebView network stack
                timeout = 60_000L
            ).resolveUsingWebView(filePage, referer = filePage)

            (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
                ?.takeIf { it.startsWith("http") }
                ?.let { emit(it) }
        }
    }

    /** pixeldra.multicloudlinks.com 302-hops to pixeldrain.com/u/<id>. */
    private suspend fun resolvePixeldrain(link: String, emit: suspend (String) -> Unit) {
        runCatching {
            val final = resolveFinalUrl(link) ?: return
            if (!final.contains("pixeldrain")) return
            val id = final.trimEnd('/').substringAfterLast('/')
            emit("https://pixeldrain.com/api/file/$id?download")
        }
    }

    /** filebee.live 301-hops to the current FilePress deployment; reuse the Filepress extractor. */
    private suspend fun resolveFilePress(
        link: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        runCatching {
            val final = resolveFinalUrl(link) ?: link
            Filepress().getUrl(final, null, subtitleCallback, callback)
        }
    }
}

class Multicloudlinks : MultiCloudLinksBase()

// ─────────────────────────────────────────────────────────────
// GDbazar  (new.gdbazar.com/file/<code>, also reached through the
// multicloudlinks GDbazar Mirror button)
// /video/<code> no longer streams - it 302s to the player page.
// /watch/<code> renders an Artplayer whose source is
//   url: window.__gdWcUrl || "https:\/\/r2u.gdbazar.live\/d\/<id>?...&action=watch"
// and that r2u url 302s onto a signed R2 file (video/mp4 with range
// support, ~3h expiry, no referer needed).
// ─────────────────────────────────────────────────────────────

internal suspend fun gdbazarStreamUrl(url: String): String? {
    val base = getBaseUrl(url)
    val code = url.trimEnd('/').substringAfterLast('/')
    // warm the session (cookies); both /file/ and /watch/ set them
    runCatching { app.get("$base/file/$code") }
    val html = runCatching {
        app.get("$base/watch/$code", headers = mapOf("Referer" to "$base/file/$code")).text
    }.getOrNull() ?: return null
    return Regex("""window\.__gdWcUrl\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)
        ?: Regex("""url:\s*window\.__gdWcUrl\s*\|\|\s*["']([^"']+)["']""").find(html)
            ?.groupValues?.get(1)?.replace("\\/", "/")
        ?.takeIf { it.startsWith("http") }
}

open class GdbazarBase : ExtractorApi() {
    override var name = "GDbazar"
    override var mainUrl = "gdbazar"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val stream = gdbazarStreamUrl(url) ?: return
            val fileName = url.trimEnd('/').substringAfterLast('/')
            callback.invoke(
                newExtractorLink("GDbazar", "GDbazar", stream, ExtractorLinkType.VIDEO) {
                    this.quality = getIndexQuality(stream)
                }
            )
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

class Gdbazar : GdbazarBase()

// ─────────────────────────────────────────────────────────────
// GDFlix  (new10.gdflix.io, gdflix.vip, gdflix.net, ...)
// File page: bootstrap list ("Name : ...", "Size : ... | Views : ...")
// + buttons: DIRECT SERVER [MGT], CLOUD DOWNLOAD (R2),
// FAST CLOUD / ZIPDISK (+ .zip trim), PixelDrain, GoFile, FSL.
// Titles stay short ("Gdflix [server]") - the file name only feeds
// the quality tag, Cloudstream renders the quality label itself.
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
        runCatching { extractGdflixLinks(url, app.get(url).document, subtitleCallback, callback) }
    }
}

class Gdflix : GdflixBase()

private suspend fun extractGdflixLinks(
    url: String,
    doc: org.jsoup.nodes.Document,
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
            text.contains("DIRECT SERVER", ignoreCase = true) -> emit(abs, "direct")

            // signed R2 redirect - resolve it to the real storage url
            text.contains("CLOUD DOWNLOAD", ignoreCase = true) -> {
                emit(resolveFinalUrl(abs) ?: abs, "cloud")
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

            // pixeldrain.com / pixeldrain.dev/u/<id> -> the download API lives on the same host
            link.contains("pixeldra", ignoreCase = true) -> {
                val pid = link.trimEnd('/').substringAfterLast('/')
                val host = getBaseUrl(link)
                if (pid.isNotBlank() && host.startsWith("http")) {
                    emit("$host/api/file/$pid?download", "pixeldrain")
                }
            }

            // GoFile mirrors (goflix.sbs/en/mirror/... or gofile.io/d/...) -> registered extractors
            text.contains("GoFile", ignoreCase = true) || link.contains("gofile", ignoreCase = true) -> {
                runCatching { com.lagradost.cloudstream3.utils.loadExtractor(abs, url, subtitleCallback, callback) }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Filepress / FileBee  (filepress.lat, filepress.link, filebee.live, ...)
// SPA platform. Every action is a JSON API gated by the server;
// Cloudflare guards the domain, so the first page request runs
// through CloudflareKiller.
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

/** FileBee runs the same SPA platform; routes every filebee.* domain through it. */
open class FileBeeBase : FilepressBase() {
    override var name = "FileBee"
    override var mainUrl = "filebee"
}

class FileBee : FileBeeBase()

// ─────────────────────────────────────────────────────────────
// TapeFamily  (advtpe.com / streamwire.net - streamtape clones)
//
// hdhub4u posts embed these as WATCH / PLAYER-2 buttons and iframes
// (advtpe.com/v/<id>, advtpe.com/e/<id>, streamwire.net/<id>). The pages
// hide the stream in the classic streamtape markup:
//   <span id="botlink">/host/get_video?id=..&expires=..&ip=..&token=TOKENxyza</span>
//   srclink = botlink + "&stream=1"
// The /v/ page keys the same links from #norobotlink / #ideoooolink
// (#captchalink carries a decoy token that answers 404 - never used).
// The token is bound to the requesting ip and expires fast, so the page
// and the get_video call must reuse one session.
// ─────────────────────────────────────────────────────────────

open class TapeFamily : ExtractorApi() {
    override var name = "TapeFamily"
    override var mainUrl = "advtpe.com"
    override val requiresReferer = false

    companion object {
        /** one of the hidden link divs that carries the REAL token */
        private val LINK_DIVS = listOf("botlink", "norobotlink", "ideoooolink", "ideoolink", "robotlink")
        /** the decoy divs (captchalink answers 404) - tried last, never first */
        private val DECOY_DIVS = listOf("captchalink")
        private val GET_VIDEO = Regex("""get_video\?id=[^'"<]+""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = HubResolver.ua)
            val html = page.text
            val fileName = page.document.title().orEmpty().ifBlank {
                url.substringAfterLast('/').substringBefore('?')
            }
            val link = (LINK_DIVS + DECOY_DIVS).firstNotNullOfOrNull { id ->
                Regex("""id=["']$id["'][^>]*>\s*([^<]+)<""").find(html)?.groupValues?.get(1)?.trim()
            } ?: GET_VIDEO.find(html)?.value ?: return
            val direct = "${getBaseUrl(page.url)}/" + link.removePrefix("/") + "&stream=1"
            // the token is ip-bound and short-lived: use it right away,
            // following redirects to the final media url (okhttp follows
            // them by default)
            val final = runCatching {
                app.get(direct, referer = page.url).url
            }.getOrNull() ?: return
            if (final == direct || !final.startsWith("http")) return
            // clones answer 404 pages for datacenter ips; only emit when a
            // media url actually came back
            if (final.contains("get_video")) return
            HubCloud.emit(name, fileName, final, page.url, HashSet(), callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

/** advtpe.com pages (WATCH / PLAYER-2 buttons and episode iframes). */
class AdvTape : TapeFamily() {
    override var name = "AdvTape"
    override var mainUrl = "advtpe.com"
}

/** streamwire.net - the same player family, its own domain. */
class StreamWire : TapeFamily() {
    override var name = "StreamWire"
    override var mainUrl = "streamwire.net"
}

/** shavetape.cash - tape clone behind hdhub4u watch-online buttons of joined posts. */
class ShaveTape : TapeFamily() {
    override var name = "ShaveTape"
    override var mainUrl = "shavetape.cash"
}


// ─────────────────────────────────────────────────────────────
// Linkrit / Linkscare  (linkrit.com/view/<code>, linkscare.net/view/<code>)
//
// "Direct" mirror buttons on ~12k posts. The view page is behind a JS
// challenge: window.location.replace('/view/<code>?ch=1&js=<JWT>') which
// only executes in a real browser, then the page carries the file. A
// WebViewResolver runs the challenge and captures the resulting page or
// redirect; when the outcome is another extractor host it is dispatched
// there, otherwise any direct media url is emitted.
// ─────────────────────────────────────────────────────────────

open class LinkritBase : ExtractorApi() {
    override var name = "Linkrit"
    override var mainUrl = "linkrit.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // 1) run the JS challenge in a WebView and get the landing url
            val landed = resolveThroughWebView(url, referer) ?: return
            val finalUrl = landed.removePrefix("https://").removePrefix("http://")
            // 2) a media url (mediafire-style direct file / .mkv / .mp4)
            if (Regex("""\.(mkv|mp4|zip|m3u8)(\?|$)""").containsMatchIn(landed)) {
                HubCloud.emit(name, url.substringAfterLast('/'), landed, null, HashSet(), callback)
                return
            }
            // 3) otherwise the landing is a file page on another supported
            //    host (hubdrive / hubcloud / filepress families) - dispatch it
            runCatching {
                com.lagradost.cloudstream3.utils.loadExtractor(landed, url, subtitleCallback, callback)
            }
            if (finalUrl != landed) runCatching {
                com.lagradost.cloudstream3.utils.loadExtractor("https://$finalUrl", url, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            // nothing emitted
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

    companion object {
        private val MEDIA_EXT = Regex(
            """(?i)\.(mp4|mkv|avi|webm|mov|m3u8|ts)([?&]|$)"""
        )
    }
}

class Linkrit : LinkritBase() {
    override var name = "Linkrit"
    override var mainUrl = "linkrit.com"
}

/** linkscare.net runs the same JS-gated view platform. */
class Linkscare : LinkritBase() {
    override var name = "Linkscare"
    override var mainUrl = "linkscare.net"
}
