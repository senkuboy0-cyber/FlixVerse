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
import com.lagradost.cloudstream3.USER_AGENT
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.getQualityFromName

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
