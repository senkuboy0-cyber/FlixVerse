package com.cinevood

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newSubtitleFile
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

// ─────────────────────────────────────────────────────────────
// Shared helpers for every extractor in this file.
// ─────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
internal fun getBaseUrl(url: String): String = try {
    val uri = URI(url)
    "${uri.scheme}://${uri.host}"
} catch (_: Exception) {
    url
}

/** numeric quality (480 / 720 / 1080 / 2160) from a file name, or Unknown */
internal fun getIndexQuality(str: String?): Int {
    if (str.isNullOrBlank()) return Qualities.Unknown.value
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return when {
        str.lowercase().contains("4k") -> 2160
        str.lowercase().contains("2k") -> 1440
        else -> Qualities.Unknown.value
    }
}

/**
 * Format label of a download link: source + codec, e.g.
 * "King.2026.1080p.WEB-DL.Hindi.x264" -> "WEB-DL H264".
 */
internal fun formatLabel(fileName: String): String {
    val source = when {
        Regex("""(?i)WEB[-_.\s]?DL|WEBDL""").containsMatchIn(fileName) -> "WEB-DL"
        Regex("""(?i)BLU[-_.\s]?RAY|BR[-_.\s]?RIP|BDRIP""").containsMatchIn(fileName) -> "BluRay"
        Regex("""(?i)HDTC|HDCAM|CAMRIP|HDTS|HQ-HDTC|HDTV-DL""").containsMatchIn(fileName) -> "CAM"
        Regex("""(?i)WEB[-_.\s]?RIP""").containsMatchIn(fileName) -> "WEBRip"
        Regex("""(?i)HDRIP|HD[-_.\s]?RIP""").containsMatchIn(fileName) -> "HDRip"
        else -> null
    }
    val codec = when {
        Regex("""(?i)H\.?265|x265|HEVC""").containsMatchIn(fileName) -> "H265"
        Regex("""(?i)H\.?264|x264|AVC""").containsMatchIn(fileName) -> "H264"
        Regex("""(?i)AV1""").containsMatchIn(fileName) -> "AV1"
        else -> null
    }
    return listOfNotNull(source, codec).joinToString(" ").ifBlank { "Video" }
}

/** Follows a redirect chain (max 7 hops) to the final url. */
internal suspend fun resolveFinalUrl(startUrl: String, referer: String? = null): String? {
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

/** url-safe base64 decode with padding fix */
internal fun b64d(s: String): String {
    val clean = s.trim().replace("-", "+").replace("_", "/")
    val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
    return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
}

/**
 * The app default user agent - never a custom one: Cloudflare ties the
 * clearance cookie to the user agent CloudflareKiller's WebView solves with,
 * so every other user agent re-triggers the slow challenge on each request.
 */
internal val SITE_UA = mapOf("User-Agent" to USER_AGENT)

/** media file endings captured by the WebView resolvers below */
internal val MEDIA_EXT = Regex(
    """(\.mkv|\.mp4|\.avi|\.webm|\.m4v|\.ts|\.m3u8|\.mpd)(\?[^"'\s<>]*)?$""",
    RegexOption.IGNORE_CASE
)

// ─────────────────────────────────────────────────────────────
// Shared emit: one process-wide url set. The same file can be
// reached through several dispatch paths at once (a hubcloud
// drive opened directly AND through an oxxfile pack), and
// per-page sets would emit its servers twice.
// ─────────────────────────────────────────────────────────────

internal object Emit {
    private val globalSeen = java.util.Collections.synchronizedSet(HashSet<String>())

    fun seen(url: String): Boolean = !globalSeen.add(url)

    suspend fun link(
        server: String,
        fileName: String,
        url: String,
        referer: String?,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        headers: Map<String, String> = emptyMap(),
        label: String? = null
    ) {
        if (!seenUrls.add(url)) return
        if (seen(url)) return
        val linkName = if (label.isNullOrBlank()) server else "$server $label"
        callback(
            newExtractorLink(server, linkName, url, ExtractorLinkType.VIDEO) {
                this.quality = getIndexQuality(fileName)
                if (referer != null) this.referer = referer
                if (headers.isNotEmpty()) this.headers = headers
            }
        )
    }
}

// ═══════════════════════════════════════════════════════════════
// HubCloud  (hubcloud.* /drive/<id> and /box/<id>)
//
// /drive/<id>: page -> "Generate Direct Download Link" (a#download or
//   var url) -> gamerxyt.com/hubcloud.php server buttons.
// /box/<id>: the page holds a "Generate Direct Download Link" anchor
//   (?t=token); the generated page carries the same button markup.
// Kept servers: T3 (t3dl.php 302 -> signed R2 mkv), FSL / FSLv2
//   (signed R2, plays with no headers), Buzz (fuckingfast.net htmx),
//   MGT (transfer.it -> MEGA), Pixel (pixeldrain, live id from JS),
//   Watch Online (play4u b64 wrapper, usually the same FSL url ->
//   deduped), direct GDrive links, Gofile (dispatched further).
// Dropped: Telegram, TBOX (deflate .zip wrap), the dead pixeldrain
//   look-alike proxy on hubcloud itself.
// ═══════════════════════════════════════════════════════════════

open class HubCloud : ExtractorApi() {
    override var name = "HubCloud"
    override var mainUrl = "hubcloud"
    override val requiresReferer = false
    companion object {
        private const val DEAD_PIXEL = "negn6f"
        private const val MEGA_API = "https://g.api.mega.co.nz/cs"
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            if (url.contains("/box/", ignoreCase = true)) {
                boxPage(url, subtitleCallback, callback)
            } else {
                drivePage(url, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /** hubcloud /box/<id>: the buttons live behind the ?t= generate anchor. */
    private suspend fun boxPage(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val page = app.get(url, headers = SITE_UA)
        val fileName = page.document.title() ?: ""
        val seenUrls = HashSet<String>()
        val generated = runCatching {
            val genUrl = page.document.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
                ?: page.document.select("a[href]").firstOrNull {
                    it.text().contains("Generate", true) &&
                        it.attr("href").startsWith("http") &&
                        it.attr("href").contains("?t=")
                }?.attr("href")
            genUrl?.let { app.get(it, headers = SITE_UA, referer = page.url) }
        }.getOrNull()
        if (generated != null) {
            pageButtons(generated.document, fileName, seenUrls, subtitleCallback, callback)
        }
        // older boxes can carry the buttons directly
        pageButtons(page.document, fileName, seenUrls, subtitleCallback, callback)
    }

    /** hubcloud /drive/<id>: page -> gamerxyt hubcloud.php -> server buttons. */
    private suspend fun drivePage(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val drivePage = app.get(url, headers = SITE_UA)
        val doc = drivePage.document
        val gamer = doc.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
            ?: Regex("""var url\s*=\s*['"]([^'"]+)['"]""").find(doc.toString())?.groupValues?.get(1)
            ?: return
        val gamerPage = app.get(gamer, headers = SITE_UA, referer = drivePage.url)
        pageButtons(gamerPage.document, doc.title() ?: "", HashSet(), subtitleCallback, callback)
    }

    /**
     * The shared server-button loop (works for the gamerxyt page and the
     * box page - same button markup, same server families).
     */
    private suspend fun pageButtons(
        doc: org.jsoup.nodes.Document,
        fileName: String,
        seenUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = doc.toString()
        // gamerxyt hides the real pixeldrain url in JS: the static markup
        // only contains the dead placeholder (negn6f) and the browser
        // replaces it.
        val jsPixel = parseJsPixel(html)

        val buttons = doc.select("a.btn[href], a[href]").map { btn ->
            val id = btn.attr("id")
            val raw = btn.attr("href").trim()
            val href = when {
                jsPixel.containsKey(id) -> jsPixel[id].orEmpty()
                id.startsWith("pxl") -> jsPixel["pxl"] ?: raw
                raw.contains(DEAD_PIXEL, ignoreCase = true) -> jsPixel["pxl"] ?: raw
                else -> raw
            }
            btn.text().trim() to href
        }.distinctBy { it.second }

        for ((text, href) in buttons) {
            if (!href.startsWith("http")) continue
            if (!text.startsWith("Download", true) && !text.startsWith("Watch", true)) continue
            if (text.contains("Telegram", true)) continue
            // TBOX = deflate .zip wrap around the file -> not playable
            if (text.contains("TBOX", true) || href.contains("/drive/zd/", true)) continue
            // dead pixeldrain look-alike proxy on hubcloud itself
            if (href.contains("pixel.hubcloud")) continue
            runCatching {
                when {
                    // the Gofile button (box pages): hand it to the built-in GoFile extractor
                    href.contains("gofile", true) ->
                        loadExtractor(href, doc.location().ifBlank { "https://hubcloud.mov/" }, subtitleCallback, callback)

                    // T3 = fast server: t3dl.php 302s to a signed R2 mkv
                    text.contains("T3", true) || href.contains("t3dl.php", true) ->
                        t3(href, fileName, seenUrls, callback)

                    // Server : 10Gbps -> gpdl/google redirect chain -> direct url
                    text.contains("10Gbps", true) || href.contains("gpdl", true) ->
                        tenGbps(href, fileName, seenUrls, callback)

                    // direct Google Drive / googleusercontent links
                    href.contains("drive.google", true) || href.contains("googleusercontent", true) ->
                        gdrive(href, fileName, seenUrls, callback)

                    text.contains("FSLv2", true) -> Emit.link("FSLv2", fileName, href, null, seenUrls, callback, label = formatLabel(fileName))
                    text.contains("FSL", true) -> Emit.link("FSL", fileName, href, null, seenUrls, callback, label = formatLabel(fileName))
                    text.contains("Buzz", true) -> buzz(href, seenUrls, callback)
                    text.contains("MGT", true) || href.contains("transfer.it", true) ->
                        mgt(href, seenUrls, callback)
                    // Pixel before "Download File": the button can be a pixeldrain link too
                    text.contains("Pixel", true) || href.contains("pixeldrain", true) ->
                        pixel(href, seenUrls, callback)
                    // Older uploads: "Download File [1.07 GB]" = direct workers.dev mkv
                    text.contains("Download File", true) -> Emit.link("HubCloud", fileName, href, null, seenUrls, callback, label = formatLabel(fileName))
                    text.startsWith("Watch", true) -> watch(href, fileName, seenUrls, callback)
                }
            }
        }
    }

    /**
     * gamerxyt hides the real pixeldrain url in JS:
     *   var pxl = "https://pixeldrain.dev/u/REALID";
     *   document.getElementById("pxl-1").href = pxl;
     * Returns: element id -> live url, plus "pxl" -> live url as generic fallback.
     */
    private fun parseJsPixel(html: String): Map<String, String> {
        val vars = HashMap<String, String>()
        Regex("""var\s+([A-Za-z_][\w]*)\s*=\s*["']([^"']+)["']""").findAll(html).forEach {
            vars[it.groupValues[1]] = it.groupValues[2]
        }
        val out = HashMap<String, String>()
        vars.filterKeys { it.startsWith("pxl") }
            .filterValues { it.contains("pixeldrain", true) }
            .forEach { (k, v) -> out[k] = v }
        if (!out.containsKey("pxl")) {
            vars.values.firstOrNull { it.contains("pixeldrain", true) }?.let { out["pxl"] = it }
        }
        // document.getElementById("pxl-1").href = pxl;
        Regex("""getElementById\(\s*["']([^"']+)["']\s*\)\s*\.\s*href\s*=\s*([A-Za-z_][\w]*)""")
            .findAll(html).forEach { m ->
                vars[m.groupValues[2]]?.let { out[m.groupValues[1]] = it }
            }
        // document.getElementById("pxl-1").href = "https://..."
        Regex("""getElementById\(\s*["']([^"']+)["']\s*\)\s*\.\s*href\s*=\s*["']([^"']+)["']""")
            .findAll(html).forEach { m -> out[m.groupValues[1]] = m.groupValues[2] }
        return out
    }

    /** Watch Online = play4u wrapper ?u=b64(url). googleusercontent decodes die with 403. */
    private suspend fun watch(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val u = Regex("[?&]u=([^&]+)").find(href)?.groupValues?.get(1) ?: return
        val real = runCatching { b64d(URLDecoder.decode(u, "UTF-8")) }.getOrNull() ?: return
        if (!real.startsWith("http") || real.contains("googleusercontent")) return
        // the play4u wrapper plays this url directly. It is usually the SAME
        // signed R2 link as the FSL download button, which is emitted first -
        // so the normal seenUrls dedupe would swallow the Watch source
        // entirely and the user would see no watch-online entry.
        if (!Emit.seen(real)) {
            Emit.link("Watch", fileName, real, null, HashSet(), callback)
        }
    }

    /** T3: hubcloud /drive/t3dl.php?id= answers 302 with a signed R2 url. */
    private suspend fun t3(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val direct = resolveFinalUrl(href) ?: return
        // resolveFinalUrl returns the input when there was no Location - that
        // means the server answered an error page, nothing to play
        if (direct == href || !direct.startsWith("http")) return
        Emit.link("T3", fileName, direct, null, seenUrls, callback)
    }

    /**
     * Server : 10Gbps: follow the redirect chain and keep the final direct url.
     * Some chains land on a wrapper page whose url keeps the target in link=.
     */
    private suspend fun tenGbps(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        var redirect = resolveFinalUrl(href) ?: href
        if (redirect.contains("link=")) {
            val raw = redirect.substringAfter("link=")
            redirect = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        if (!redirect.startsWith("http")) return
        Emit.link("10Gbps", fileName, redirect, null, seenUrls, callback)
    }

    /** Direct Google links: drive.google.com file links -> usercontent download endpoint. */
    private suspend fun gdrive(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val url = if (href.contains("drive.google", true)) {
            val id = Regex("/file/d/([A-Za-z0-9_-]+)").find(href)?.groupValues?.get(1)
                ?: Regex("[?&]id=([A-Za-z0-9_-]+)").find(href)?.groupValues?.get(1)
            if (id != null) "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t" else href
        } else {
            href
        }
        Emit.link("GDrive", fileName, url, null, seenUrls, callback)
    }

    /** pixeldrain.dev/u/ID -> api/file/ID (skip dead placeholder negn6f) */
    private suspend fun pixel(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        if (href.contains("pixel.hubcloud", ignoreCase = true)) return
        val id = Regex("""/(?:u|file)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.get(1) ?: return
        if (id.equals(DEAD_PIXEL, ignoreCase = true)) return
        val host = if (href.contains("pixeldrain.com", ignoreCase = true)) "https://pixeldrain.com" else "https://pixeldrain.dev"
        // verify the file is alive before emitting (can_download + size)
        val infoRes = try {
            app.get("$host/api/file/$id/info", headers = SITE_UA + mapOf("Accept" to "application/json"))
        } catch (_: Exception) {
            return
        }
        if (!infoRes.isSuccessful) return
        val obj = try {
            JSONObject(infoRes.text)
        } catch (_: Exception) {
            return
        }
        if (obj.has("can_download") && !obj.optBoolean("can_download", true)) return
        if (obj.optLong("size", 1L) <= 0L) return
        Emit.link("Pixel", "", "$host/api/file/$id", "$host/", seenUrls, callback)
    }

    // ─────────────────────── Buzz  (fuckingfast.net, buzzheavier family) ───────────────────────

    private val BUZZ_FILE_ID = Regex("""([a-z0-9]{8,20})/?(?:\?[^/]*)?$""", RegexOption.IGNORE_CASE)
    private val BUZZ_MEDIA = Regex("""\.(mkv|mp4|avi|webm|m4v|ts)(\?|$)""", RegexOption.IGNORE_CASE)

    private fun buzzFileId(url: String): String {
        return url.trimEnd('/').substringAfterLast('/')
            .takeIf { it.matches(BUZZ_FILE_ID) }
            ?: BUZZ_FILE_ID.find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/')
    }

    /**
     * Cloudflare guards the file page, so the first request runs through
     * CloudflareKiller. The page's htmx button carries the tokenized download
     * url; the same url asked with HX-Request:true answers an HX-Redirect
     * header holding the direct CDN link (ts.buzzheavier.com/d/...).
     */
    private suspend fun buzz(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        try {
            val base = runCatching { getBaseUrl(resolveFinalUrl(href) ?: href) }
                .getOrDefault("https://fuckingfast.net")
            val cf = CloudflareKiller()
            val page = runCatching {
                app.get("$base/${buzzFileId(href)}", interceptor = cf, timeout = 60).text
            }.getOrElse {
                app.get("$base/${buzzFileId(href)}", timeout = 60).text
            }
            val hxGet = Regex("""<a[^>]*hx-get=["']([^"']*download[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(page)?.groupValues?.get(1)
                ?: run {
                    Regex("""href=["']([^"']*/download[^"']*)["']""", RegexOption.IGNORE_CASE)
                        .find(page)?.groupValues?.get(1)
                } ?: return
            val tokenLink = when {
                hxGet.startsWith("http") -> hxGet
                else -> "$base/${hxGet.trimStart('/')}"
            }
            val res = app.get(
                tokenLink,
                headers = mapOf(
                    "HX-Request" to "true",
                    "HX-Current-URL" to "$base/${buzzFileId(href)}",
                    "Sec-Fetch-Dest" to "empty",
                    "Sec-Fetch-Mode" to "cors",
                    "Sec-Fetch-Site" to "same-origin",
                    "Accept" to "*/*",
                    "Referer" to "$base/${buzzFileId(href)}"
                ),
                allowRedirects = false,
                timeout = 60
            )
            val direct = res.headers["HX-Redirect"]
                ?: res.headers["hx-redirect"]
                ?: res.headers["Location"]
                ?: res.headers["location"]
            if (direct != null && direct.startsWith("http")) {
                Emit.link("Buzz", "", direct, null, seenUrls, callback)
                return
            }
            // some deployments answer with the link in the body instead
            Regex("""https?://[^\s"'<>]+""").findAll(res.text)
                .map { it.value }
                .firstOrNull { it.contains("download", true) || BUZZ_MEDIA.containsMatchIn(it) }
                ?.let { Emit.link("Buzz", "", it, null, seenUrls, callback) }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    // ─────────────────────── MGT  (transfer.it/t/<id> - MEGA backed) ───────────────────────

    /**
     * transfer.it/t/<id>: the transfer's file list comes from the MEGA api
     * (cs?x=<id>, command f); the biggest file node handle goes into
     * cs/g?x=<id>&n=<node>&fn=... which 302s to a signed
     * userstorage.mega.co.nz url - a plain file with range support.
     */
    private suspend fun mgt(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val xh = href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: return
        val nodes = runCatching {
            val res = app.post(
                "$MEGA_API?x=$xh",
                headers = mapOf("Content-Type" to "application/json"),
                requestBody = """[{"a":"f","c":1,"r":1}]""".toRequestBody("application/json".toMediaType())
            )
            JSONArray(res.text).optJSONObject(0)?.optJSONArray("f")
        }.getOrNull() ?: return
        var bestH: String? = null
        var bestS = -1L
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            if (n.optInt("t", 1) != 0) continue
            val h = n.optString("h")
            if (h.isBlank()) continue
            val s = n.optLong("s", 0L)
            if (s > bestS) {
                bestS = s
                bestH = h
            }
        }
        val node = bestH ?: return
        val red = app.get(
            "$MEGA_API/g?x=$xh&n=$node&fn=video.mkv",
            headers = SITE_UA + mapOf("Referer" to "https://transfer.it/"),
            allowRedirects = false
        )
        val direct = red.headers["Location"] ?: red.headers["location"] ?: return
        if (!direct.startsWith("http") || direct.contains("transfer.it")) return
        Emit.link("MGT", "", direct, null, seenUrls, callback)
    }
}

// ═══════════════════════════════════════════════════════════════
// OxxFile  (oxxfile.info /p/<code> packs and /s/<code> single files)
//
// /p/<code>: GET /api/packs/<code>/ answers every episode with all its
//   host links (hubcloud, filepress, viking, gdtot, google drive) -
//   each link is dispatched to its own extractor.
// /s/<code>: GET /api/s/<code>/ tells which hosts exist; POST
//   /api/s/<code>/<host>/ {"driveId":"dummy"} generates the link
//   (hubcloud / filepress / viking / pixeldrain / gdtot / cloud).
// ═══════════════════════════════════════════════════════════════

class OxxFile : ExtractorApi() {
    override var name = "OxxFile"
    override var mainUrl = "oxxfile"
    override val requiresReferer = false

    companion object {
        /** hosts the /s/ generate api serves, with the response field names */
        private val GENERATE_HOSTS = listOf(
            "hubcloud" to "hubcloudLink",
            "filepress" to "filepressLink",
            "viking" to "vikingLink",
            "pixeldrain" to "pixeldrainLink",
            "gdtot" to "gdtotLink"
        )
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            if (url.contains("/p/", true)) packPage(url, subtitleCallback, callback)
            else if (url.contains("/s/", true)) singlePage(url, subtitleCallback, callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /** a pack: expand every item and dispatch its host links */
    private suspend fun packPage(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val host = getBaseUrl(url)
        val code = Regex("""/p/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1) ?: return
        val items = OxxPack.fetch(url) ?: return
        for (item in items) {
            for (link in item.allLinks()) {
                runCatching { loadExtractor(link, "$host/", subtitleCallback, callback) }
            }
        }
    }

    /** a single file: ask the generate api for every available host */
    private suspend fun singlePage(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val host = getBaseUrl(url)
        val code = Regex("""/s/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1) ?: return
        val headers = mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "Origin" to host,
            "Referer" to url
        )

        // info first: which hosts this file has (a missing flag means "try")
        val info = runCatching {
            JSONObject(app.get("$host/api/s/$code/", headers = headers, timeout = 30).text)
        }.getOrNull()

        for ((hostKind, field) in GENERATE_HOSTS) {
            val flagKey = "has${hostKind.replaceFirstChar { it.uppercase() }}"
            if (info?.has(flagKey) == true && !info.optBoolean(flagKey, true)) continue
            val res = runCatching {
                app.post(
                    "$host/api/s/$code/$hostKind/",
                    headers = headers,
                    json = mapOf("driveId" to "dummy"),
                    timeout = 60
                )
            }.getOrNull() ?: continue
            val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: continue
            if (!obj.optBoolean("success", false)) continue
            val link = obj.optString(field).takeIf { it.startsWith("http") } ?: continue
            runCatching { loadExtractor(link, "$host/", subtitleCallback, callback) }
        }
    }
}

// ═══════════════════════════════════════════════════════════════
// DriveHub  (drivehub.* /file/<id>)
//
// The page is behind a Cloudflare Turnstile wall: passing it answers
// a secure session token, and POST <page>?ajax_secure_action=
// resolve_mirror&secure_token=...&target=<mirror> returns the
// direct url of that mirror (r2 / instant / gd / ...). The WebView
// resolver clicks the first mirror button as soon as the wall
// passes and the navigation is intercepted.
// ═══════════════════════════════════════════════════════════════

class DriveHub : ExtractorApi() {
    override var name = "DriveHub"
    override var mainUrl = "drivehub"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = SITE_UA, timeout = 60)
            val fileName = page.document.selectFirst("title")?.text()?.substringBefore(" - DriveHub")?.trim() ?: ""

            // the direct approach first: some files answer the secure api
            // without the wall (an already-passed cf_clearance lives in the
            // shared cookie jar)
            val pageToken = Regex("""const pageToken = '([a-f0-9]+)'""").find(page.text)?.groupValues?.get(1)
            val fileId = Regex("""/file/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            if (pageToken != null && fileId != null) {
                val verified = runCatching {
                    app.post(
                        "${getBaseUrl(url)}/ajax.php?ajax=verify-captcha",
                        headers = mapOf("Content-Type" to "application/json") + SITE_UA,
                        json = mapOf("token" to "", "id" to fileId, "pt" to pageToken),
                        timeout = 30
                    )
                }.getOrNull()
                val secureToken = verified?.let { runCatching { JSONObject(it.text) }.getOrNull() }
                    ?.takeIf { it.optBoolean("success", false) }?.optString("secure_token")
                if (!secureToken.isNullOrBlank()) {
                    for (target in listOf("instant", "r2")) {
                        val resolved = runCatching {
                            app.post(
                                url,
                                headers = mapOf(
                                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                                    "X-Requested-With" to "XMLHttpRequest"
                                ) + SITE_UA,
                                data = mapOf(
                                    "ajax_secure_action" to "resolve_mirror",
                                    "secure_token" to secureToken,
                                    "target" to target
                                ),
                                timeout = 60
                            )
                        }.getOrNull() ?: continue
                        val obj = runCatching { JSONObject(resolved.text) }.getOrNull() ?: continue
                        val link = obj.optString("url").takeIf { it.startsWith("http") } ?: continue
                        Emit.link("DriveHub", fileName, link, getBaseUrl(url) + "/", HashSet(), callback, label = formatLabel(fileName))
                    }
                }
            }

            // turnstile wall: let the WebView pass it, click the first mirror
            // button once the buttons render, intercept the redirect
            val script = """
                (function(){
                    function go(){
                        try {
                            var btn = document.querySelector('.js-secure-mirror');
                            if (btn) { btn.click(); return; }
                        } catch (e) {}
                        setTimeout(go, 1000);
                    }
                    setTimeout(go, 1500);
                })();
            """.trimIndent()
            val (fixed, extras) = WebViewResolver(
                interceptUrl = Regex("""(r2\.dev|workers\.dev|googleusercontent|\.data\.gd|drive\.usercontent|\.mkv|\.mp4|\.m3u8)"""),
                useOkhttp = false,
                script = script,
                timeout = 70_000L
            ).resolveUsingWebView(url, referer = url)
            val link = fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString()
            if (link != null && link.startsWith("http")) {
                Emit.link("DriveHub", fileName, link, getBaseUrl(url) + "/", HashSet(), callback, label = formatLabel(fileName))
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ═══════════════════════════════════════════════════════════════
// VikingFile  (vikingfile.com/f/<id> and mirrors)
//
// Turnstile-protected file page; the page script fills the
// #download-link anchor once the widget is solved and the WebView
// captures the media navigation.
// ═══════════════════════════════════════════════════════════════

class VikingFile : ExtractorApi() {
    override var name = "VikingFile"
    override var mainUrl = "vikingfile"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // resolve the current deployment (the brand 302-hops between domains)
            val pageUrl = runCatching { resolveFinalUrl(url, referer) }.getOrNull() ?: url

            val script = """
                (function(){
                    function check(){
                        try {
                            var el = document.getElementById('download-link');
                            var u = el && el.getAttribute ? (el.getAttribute('href') || '') : '';
                            if (u && /^https?:\/\//.test(u) && !window.__vikDone) {
                                window.__vikDone = true;
                                window.location.href = u;
                            }
                        } catch (e) {}
                        if (!window.__vikDone) setTimeout(check, 1000);
                    }
                    setTimeout(check, 1500);
                })();
            """.trimIndent()

            val (fixed, extras) = WebViewResolver(
                interceptUrl = MEDIA_EXT,
                useOkhttp = false, // turnstile needs the real WebView network stack
                script = script,
                timeout = 70_000L
            ).resolveUsingWebView(pageUrl, referer = pageUrl)

            val link = fixed?.url?.toString()
                ?: extras.firstOrNull()?.url?.toString()

            if (link != null && link.startsWith("http")) {
                callback.invoke(
                    newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                        this.quality = getIndexQuality(link)
                    }
                )
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ═══════════════════════════════════════════════════════════════
// Vidara  (vidara.to / vidaraa.cc /e/<code> watch pages)
//
// A jwplayer page: POST /api/stream {filecode, device, codecs}
// answers the streaming_url (m3u8) and every subtitle track. The
// mirror domain runs the same api.
// ═══════════════════════════════════════════════════════════════

class Vidara : ExtractorApi() {
    override var name = "Vidara"
    override var mainUrl = "vidara"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = getBaseUrl(url)
            val filecode = Regex("""/e/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
                ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() }
                ?: return

            val res = app.post(
                "$base/api/stream",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Origin" to base,
                    "Referer" to "$base/e/$filecode"
                ) + SITE_UA,
                json = mapOf(
                    "filecode" to filecode,
                    "device" to "android",
                    "codecs" to listOf("av1", "h265")
                ),
                timeout = 60
            )
            val obj = JSONObject(res.text)
            val stream = obj.optString("streaming_url").takeIf { it.startsWith("http") } ?: return

            callback.invoke(
                newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
                    this.referer = "$base/"
                    this.quality = Qualities.Unknown.value
                }
            )

            // subtitle tracks: [{language, file_path}]
            val subs = obj.optJSONArray("subtitles")
            if (subs != null) {
                val seen = HashSet<String>()
                for (i in 0 until subs.length()) {
                    val s = subs.optJSONObject(i) ?: continue
                    val file = s.optString("file_path").takeIf { it.startsWith("http") } ?: continue
                    val lang = s.optString("language").ifBlank { "Subtitle" }
                    if (seen.add(file)) subtitleCallback(newSubtitleFile(lang, file))
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ═══════════════════════════════════════════════════════════════
// StrmUp  (strmup.to watch pages)
//
// The watch-online host of the series pages. The page is a player
// wrapper; the stream api is tried in the vidara shape first (same
// player family), then any direct media url / iframe of the page.
// ═══════════════════════════════════════════════════════════════

class StrmUp : ExtractorApi() {
    override var name = "StrmUp"
    override var mainUrl = "strmup"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = getBaseUrl(url)
            val filecode = url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: return

            // 1) the /api/stream shape (same player family as vidara)
            val stream = runCatching {
                val res = app.post(
                    "$base/api/stream",
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Origin" to base,
                        "Referer" to url
                    ) + SITE_UA,
                    json = mapOf("filecode" to filecode, "device" to "android", "codecs" to listOf("av1", "h265")),
                    timeout = 60
                )
                val obj = JSONObject(res.text)
                obj.optString("streaming_url").takeIf { it.startsWith("http") }
            }.getOrNull()

            if (stream != null) {
                callback.invoke(
                    newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
                        this.referer = "$base/"
                        this.quality = Qualities.Unknown.value
                    }
                )
                return
            }

            // 2) parse the page: a direct media url or an embedded player
            val page = app.get(url, headers = SITE_UA, referer = referer, timeout = 60)
            val html = page.text

            // iframe of another player host -> dispatch there
            for (m in Regex("""<iframe[^>]+src=["']([^"']+)["']""").findAll(html)) {
                val src = m.groupValues[1]
                if (!src.startsWith("http")) continue
                if (Regex("""(?i)strmup\.|/ads|doubleclick""").containsMatchIn(src)) continue
                runCatching { loadExtractor(src, url, subtitleCallback, callback) }
            }

            // direct media urls on the page (jwplayer / videojs sources)
            for (m in Regex("""https?://[^\s"'<>]+\.(?:m3u8|mpd|mp4|mkv)(?:\?[^\s"'<>]*)?""").findAll(html)) {
                val link = m.value
                if (Regex("""(?i)/ads?/|/track|\.jpg|\.png""").containsMatchIn(link)) continue
                callback.invoke(
                    newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                        this.referer = "$base/"
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ═══════════════════════════════════════════════════════════════
// Vinovo  (vinovo.to /d/<code> download and /e/<code> embed pages)
//
// The embed page builds the stream url behind a recaptcha check
// (POST /api/file/url/<code>), stores it in the global `furl` and
// redirects. The WebView resolver waits for furl / the redirect and
// captures the media navigation.
// ═══════════════════════════════════════════════════════════════

class Vinovo : ExtractorApi() {
    override var name = "Vinovo"
    override var mainUrl = "vinovo"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = getBaseUrl(url)
            val code = url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: return
            // the download page embeds /e/<code> - the embed page holds the player
            val embedUrl = if (url.contains("/d/", true)) "$base/e/$code" else url

            val script = """
                (function(){
                    function check(){
                        try {
                            if (typeof furl !== 'undefined' && furl && /^https?:\/\//.test(furl) && !window.__vinoDone) {
                                window.__vinoDone = true;
                                window.location.href = furl;
                                return;
                            }
                        } catch (e) {}
                        setTimeout(check, 1000);
                    }
                    setTimeout(check, 1500);
                })();
            """.trimIndent()

            val (fixed, extras) = WebViewResolver(
                interceptUrl = Regex("""(\.m3u8|\.mp4|\.mkv|vincdn|/stream/)"""),
                useOkhttp = false,
                script = script,
                timeout = 70_000L
            ).resolveUsingWebView(embedUrl, referer = "$base/")

            val link = fixed?.url?.toString()
                ?: extras.firstOrNull()?.url?.toString()

            if (link != null && link.startsWith("http")) {
                callback.invoke(
                    newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                        this.referer = "$base/"
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ═══════════════════════════════════════════════════════════════
// DoodStream  (dood.to / d000d.com / dooood.com / ds2play.com /e/)
//
// The embed page requests /pass_md5/<id>/<token>, whose plain-text
// answer is the cdn base of the file; the playable url is that base
// + 10 random chars + "?token=<token>&expiry=<now>" (the page's
// own makePlay()). The cdn answers 302 to the final video host,
// which ExoPlayer follows itself.
// ═══════════════════════════════════════════════════════════════

open class DoodBase : ExtractorApi() {
    override var name = "DoodStream"
    override var mainUrl = "dood"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val host = getBaseUrl(url)
            val html = app.get(url, headers = SITE_UA, referer = referer, timeout = 60).text
            val md5Path = Regex("""['"](?:https?://[^'"]*)?/pass_md5/([^'"]+)['"]""")
                .find(html)?.groupValues?.get(1) ?: return
            val token = md5Path.substringAfterLast('/')

            // plain-text answer: the cdn base of the file (follows a 301 to
            // the current delivery domain itself)
            val cdnBase = app.get(
                "$host/pass_md5/$md5Path",
                headers = SITE_UA,
                referer = url,
                timeout = 60
            ).text.trim()
            if (!cdnBase.startsWith("http")) return

            // makePlay(): 10 random chars + token + expiry
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val random = buildString { repeat(10) { append(chars.random()) } }
            val direct = "$cdnBase$random?token=$token&expiry=${System.currentTimeMillis()}"

            Emit.link(name, "", direct, null, HashSet(), callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

/** the delivery mirrors seen on the filepress pages (one class each so
 *  loadExtractor routes every domain of the family here) */
class Dood : DoodBase() {
    override var mainUrl = "dood"          // dood.to / dood.la / dood.wf / ...
}
class D000d : DoodBase() {
    override var name = "DoodStream"        // d000d.com
    override var mainUrl = "d000d"
}
class Dooood : DoodBase() {
    override var mainUrl = "dooood"         // dooood.com
}
class Ds2Play : DoodBase() {
    override var mainUrl = "ds2play"         // ds2play.com
}

// ═══════════════════════════════════════════════════════════════
// StreamWish  (streamwish.com / embedwish.com / wishonly.site /
// awish.* /e/<code>)
//
// The embed page packs its jwplayer setup in an eval(p,a,c,k,e,d)
// packer; unpacking reveals the links object holding the hls
// entries (hls2 = master.m3u8, hls3 = master.txt variant) and the
// player plays the first one present (hls4 || hls3 || hls2).
// ═══════════════════════════════════════════════════════════════

open class StreamWishBase : ExtractorApi() {
    override var name = "StreamWish"
    override var mainUrl = "streamwish"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = SITE_UA, referer = referer, timeout = 60).text
            val packed = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\.split\('\|'\)\)\)""")
                .find(page)?.value
                ?: Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?'\.split\('\|'\)""").find(page)?.value
                ?: return

            val unpacked = JsUnpacker(packed).unpack() ?: return

            // the page plays hls4 || hls3 || hls2 - collect every entry
            val links = Regex("""["'](hls\d+)["']\s*:\s*"(https?://[^"]+)"""")
                .findAll(unpacked).map { it.groupValues[2] }.toList()
            if (links.isEmpty()) return

            val base = getBaseUrl(url)
            val pick = links.firstOrNull { it.endsWith(".m3u8") || it.contains(".m3u8?") }
                ?: links.first()
            val m3u8 = if (pick.startsWith("http")) pick else "$base${if (pick.startsWith("/")) pick else "/$pick"}"

            callback.invoke(
                newExtractorLink(name, name, m3u8, ExtractorLinkType.M3U8) {
                    this.referer = "$base/"
                    this.quality = Qualities.Unknown.value
                }
            )
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

/** the streamwish family mirrors (one class each so loadExtractor
 *  routes every domain of the family here) */
class StreamWish : StreamWishBase() {
    override var mainUrl = "streamwish"     // streamwish.com / streamwish.to
}
class EmbedWish : StreamWishBase() {
    override var mainUrl = "embedwish"      // embedwish.com
}
class WishOnly : StreamWishBase() {
    override var mainUrl = "wishonly"       // wishonly.site
}
class Awish : StreamWishBase() {
    override var mainUrl = "awish"           // awish.pro / awish.info
}
class VidWish : StreamWishBase() {
    override var mainUrl = "vidwish"         // vidwish.com
}
