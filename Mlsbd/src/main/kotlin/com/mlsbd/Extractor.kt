package com.mlsbd

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import org.jsoup.nodes.Document

// ─────────────────────────────────────────────────────────────
// Shared helpers
// ─────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
fun getBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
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
            app.head(currentUrl, allowRedirects = false, timeout = 2500L, referer = referer)
        }.getOrNull() ?: return null

        val location = res.headers["Location"] ?: res.headers["location"]
        if (location.isNullOrEmpty()) return currentUrl
        currentUrl = location
    }
    return currentUrl
}

// ─────────────────────────────────────────────────────────────
// GdxFiles  (gdxfiles.com/file/<id> - Laravel based multi-host page)
// Routes (all server-gated, nothing is constructed):
//   /file/r2/<id>?hash=         -> 302 to a signed Cloudflare R2 url (24h)
//   /file/<id>/watch?hash=      -> jwplayer page, SRC = the same signed R2 url
//   /file/pixeldrain/<id>?hash= -> status API -> download_url (account filesystem copy)
//   /file/gofile/<id>?hash=     -> status API -> download_url -> GoFile extractor
//   /file/multiup/<id>?hash=    -> mirror list only, no direct link - skipped
// Link name format: "Gdxfiles [source] [quality]"
// ─────────────────────────────────────────────────────────────

open class GdxFilesBase : ExtractorApi() {
    override var name = "Gdxfiles"
    override var mainUrl = "https://*.gdxfiles.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(url).document
            extractGdxFilesLinks(url, doc, subtitleCallback, callback)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

class Gdxfiles : GdxFilesBase()

class GdxfilesApex : GdxFilesBase() {
    override var mainUrl = "https://gdxfiles.*"
}

// robust handle: matches any subdomain and any TLD the brand rotates onto
class GdxfilesHandle : GdxFilesBase() {
    override var mainUrl = "gdxfiles.*"
}

internal suspend fun extractGdxFilesLinks(
    url: String,
    doc: Document,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val base = getBaseUrl(url)
    val fileId = Regex("""/file/([A-Za-z0-9]+)/""").find(url)?.groupValues?.get(1)
        ?: url.trimEnd('/').substringAfterLast('/')
    val fileName = doc.title().substringBefore(" |").trim().ifBlank { fileId }
    val quality = getIndexQuality(fileName)

    suspend fun emit(link: String, server: String) {
        callback.invoke(
            newExtractorLink("Gdxfiles", "Gdxfiles [$server]", link, ExtractorLinkType.VIDEO) {
                this.quality = quality
            }
        )
    }

    val hrefs = doc.select("a[href]").mapNotNull { a ->
        a.attr("abs:href").ifBlank { a.attr("href") }.takeIf { it.isNotBlank() }
    }

    fun absolute(link: String) = if (link.startsWith("http")) link else "$base$link"

    val r2Route = hrefs.firstOrNull { it.contains("/file/r2/$fileId?hash=") }
    val watchRoute = hrefs.firstOrNull { it.contains("/file/$fileId/watch?hash=") }
    val pixeldrainRoute = hrefs.firstOrNull { it.contains("/file/pixeldrain/$fileId?hash=") }
    val gofileRoute = hrefs.firstOrNull { it.contains("/file/gofile/$fileId?hash=") }

    // 1) R2 - 24h signed url straight from the 302 Location header
    if (r2Route != null) runCatching {
        val routeHtml = app.get(absolute(r2Route)).text
        val dlHash = Regex("""download\?hash=([a-f0-9]{32})""").find(routeHtml)?.groupValues?.get(1)
        if (dlHash != null) {
            val res = app.get("$base/file/r2/$fileId/download?hash=$dlHash", allowRedirects = false)
            val location = res.headers["location"] ?: res.headers["Location"]
            if (!location.isNullOrBlank() && location.startsWith("http")) {
                emit(location, "r2")
            } else {
                resolveFinalUrl("$base/file/r2/$fileId/download?hash=$dlHash")
                    ?.takeIf { it.contains("r2.cloudflarestorage.com") }
                    ?.let { emit(it, "r2") }
            }
        }
    }

    // 2) Watch - jwplayer SRC, only when the file page itself links the watch route
    if (watchRoute != null) runCatching {
        val html = app.get(absolute(watchRoute)).text
            .replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val src = Regex("""(?:const|var|let)?\s*SRC\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""https://[a-z0-9]+\.r2\.cloudflarestorage\.com/[^"'\\\s]+""").find(html)?.value
        src?.takeIf { it.startsWith("http") }?.let { emit(it, "watch") }
    }

    // 3) Pixeldrain - completed uploads only; the copy lives in the uploader's
    //    account filesystem, so the playable endpoint is /api/filesystem/<id>
    if (pixeldrainRoute != null) runCatching {
        val host = Regex("""/file/pixeldrain/([^/?#']+)""").find(pixeldrainRoute)?.groupValues?.get(1) ?: fileId
        var direct: String? = null
        repeat(3) {
            val body = app.get("$base/file/pixeldrain/$host/status").parsedSafe<Map<String, Any?>>()
            when (body?.get("status")) {
                "completed" -> {
                    val dlUrl = (body["download_url"] as? String)?.takeIf { it.contains("pixeldrain.com") }
                    if (dlUrl != null) {
                        val pid = dlUrl.trimEnd('/').substringAfterLast('/')
                        direct = "https://pixeldrain.com/api/filesystem/$pid"
                    }
                    return@repeat
                }
                "processing" -> delay(5000L)
                else -> return@repeat
            }
        }
        direct?.let { emit(it, "pixeldrain") }
    }

    // 4) Gofile - same async pattern, hand the finished link to the GoFile extractor
    if (gofileRoute != null) runCatching {
        val host = Regex("""/file/gofile/([^/?#']+)""").find(gofileRoute)?.groupValues?.get(1) ?: fileId
        val body = app.get("$base/file/gofile/$host/status").parsedSafe<Map<String, Any?>>()
        if (body?.get("status") == "completed") {
            (body["download_url"] as? String)
                ?.takeIf { it.startsWith("http") }
                ?.let { loadExtractor(it, subtitleCallback = subtitleCallback, callback = callback) }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// MultiCloudLinks  (new3.multicloudlinks.com/view/<code>)
// Every mirror button on the view page is resolved separately:
//   Watch Online        -> /watch/<code> page embeds streamSrc
//   Instant Download    -> reqinstant...&api=1 -> {"finalUrl"} -> googleusercontent link
//   Turbo Download (R2) -> multidownload.click signed url, 302s to itself +action=download
//   GDbazar Mirror      -> /video/<code> once the server cached the file
//   VikingFile Mirror   -> Turnstile-protected, WebView captures the media request
//   Pixeldrain Mirror   -> 302 to pixeldrain.com/u/<id> -> /api/file/<id>?download
//   FilePress Mirror    -> filebee 301-hops to the current deployment -> Filepress extractor
//   GDFlix Mirror       -> intentionally skipped (requested)
// Link name format: "Multicloudlinks [source] [quality]"
// ─────────────────────────────────────────────────────────────

open class MultiCloudLinksBase : ExtractorApi() {
    override var name = "Multicloudlinks"
    override var mainUrl = "https://*.multicloudlinks.*"
    override val requiresReferer = false

    companion object {
        // Watch page: var/const streamSrc = "https://dr1.multidownload.click/d/<id>?...&action=watch"
        private val STREAM_SRC_REGEX = Regex("""streamSrc\s*=\s*["']([^"']+)["']""")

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
                    // explicitly excluded by request
                    text.contains("GDFlix", ignoreCase = true) -> continue

                    text.contains("Watch Online", ignoreCase = true) || link.contains("/watch/") ->
                        resolveWatch(link) { emit(it, "watch") }

                    text.contains("Instant", ignoreCase = true) || link.contains("reqinstant.") ->
                        resolveInstant(link) { emit(it, "instant") }

                    // signed url that 302-redirects to itself with &action=download (direct file)
                    text.contains("Turbo", ignoreCase = true) || link.contains("multidownload.") ->
                        emit(link, "turbo r2")

                    text.contains("GDbazar", ignoreCase = true) || link.contains("gdbazar.") ->
                        resolveGdbazar(link) { emit(it, "gdbazar") }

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
     * gdbazar.xyz/file/<code> - /video/<code> answers 202 text/html while the server is
     * still caching the file, and 200 video streams once ready. /wn/<code>?status=1 reports
     * progress; the same warm-up request also starts the cache job.
     */
    private suspend fun resolveGdbazar(link: String, emit: suspend (String) -> Unit) {
        runCatching {
            val base = getBaseUrl(link)
            val code = link.trimEnd('/').substringAfterLast('/')

            // warm the session (cookies) and trigger the server-side cache job
            app.get("$base/file/$code")

            runCatching {
                val res = app.head("$base/video/$code", allowRedirects = false)
                val type = (res.headers["Content-Type"] ?: res.headers["content-type"]).orEmpty()
                if (type.startsWith("video/") || type.contains("matroska")) {
                    emit("$base/video/$code")
                    return
                }
            }

            // cold cache: poll the same status endpoint the /wn/ page uses (~56s budget)
            repeat(7) {
                delay(8000)
                val body = runCatching { app.get("$base/wn/$code?status=1").text }.getOrNull()
                    ?: return@repeat
                if (body.contains("\"ready\":true") || body.contains("\"ready\": true")) {
                    emit("$base/video/$code")
                    return
                }
            }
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

class MulticloudlinksApex : MultiCloudLinksBase() {
    override var mainUrl = "https://multicloudlinks.*"
}

// robust handle: matches any subdomain and any TLD the brand rotates onto
class MulticloudlinksHandle : MultiCloudLinksBase() {
    override var mainUrl = "multicloudlinks.*"
}

// ─────────────────────────────────────────────────────────────
// HubCloud - kept as-is (hubcloud.* rotations)
// ─────────────────────────────────────────────────────────────

open class HubCloud : ExtractorApi() {
    override val name: String = "Hub-Cloud"
    override val mainUrl: String = "https://hubcloud.*"
    override val requiresReferer = false

    fun extractDoubleAtob(html: String): String? {
        val regex = Regex("""var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]\s*\)\s*\)""")
        return regex.find(html)?.groupValues?.get(1)?.let {
            String(
                android.util.Base64.decode(
                    String(android.util.Base64.decode(it, android.util.Base64.DEFAULT)),
                    android.util.Base64.DEFAULT
                )
            )
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val baseUrl = getBaseUrl(url)

        val doc = app.get(url).document

        var link = if (url.contains("/video/")) {
            doc.selectFirst("div.vd > center > a")?.attr("href") ?: ""
        } else {
            val scriptTag = doc.selectFirst("script:containsData(url)")?.toString() ?: ""
            if (url.contains("vcloud")) {
                extractDoubleAtob(scriptTag) ?: ""
            } else {
                Regex("var url = '([^']*)'").find(scriptTag)?.groupValues?.get(1) ?: ""
            }
        }

        if (!link.startsWith("https://")) link = baseUrl + link

        val document = app.get(link).document
        val header = document.select("div.card-header").text()
        val quality = getIndexQuality(header)

        suspend fun myCallback(link: String, server: String = "") {
            callback.invoke(
                newExtractorLink(
                    "${name}${server}",
                    "${name}${server}",
                    link,
                    ExtractorLinkType.VIDEO
                ) {
                    this.quality = quality
                    this.headers = mapOf("Referer" to baseUrl)
                }
            )
        }

        for (anchor in document.select("h2 a.btn")) {
            val link = anchor.attr("href")
            val text = anchor.text()

            if (text.contains("FSL Server")) myCallback(link, "[FSL Server]")
            else if (text.contains("FSLv2")) myCallback(link, "[FSLv2 Server]")
            else if (text.contains("Mega Server")) myCallback(link, "[Mega Server]")
            else if (text.contains("Download File")) myCallback(link)
            else if (text.contains("BuzzServer")) {
                val dlink = app.get("$link/download", referer = link, allowRedirects = false).headers["hx-redirect"] ?: ""
                val linkBase = getBaseUrl(link)
                if (dlink != "") myCallback(linkBase + dlink, "[BuzzServer]")
            } else if (link.contains("pixeldra")) {
                val linkBase = getBaseUrl(link)
                val finalURL = if (link.contains("download", true)) link
                else "$linkBase/api/file/${link.substringAfterLast("/")}?download"
                myCallback(finalURL, "[Pixeldrain]")
            } else if (text.contains("Server : 10Gbps")) {
                var redirectUrl = resolveFinalUrl(link, baseUrl) ?: link
                if (redirectUrl.contains("link=")) redirectUrl = redirectUrl.substringAfter("link=")
                myCallback(redirectUrl, "[Download]")
            } else if (text.contains("Gofile")) loadExtractor(link, "", subtitleCallback, callback)
        }
    }
}
