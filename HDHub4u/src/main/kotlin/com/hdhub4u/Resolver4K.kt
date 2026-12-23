package com.hdhub4u

import android.util.Base64
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * 4K-HDHub link chain:
 * greenmotors (?id=) -> s('o','...') -> b64 -> b64 -> rot13 -> b64 -> JSON {o: b64(target)}
 * -> hubcloud.<tld>/drive/ID  (or hubdrive.blog/file/N which links to the same hubcloud drive)
 * -> gamerxyt.com/hubcloud.php -> server buttons.
 *
 * Kept: FSL / FSLv2 (signed R2, plays with no headers), Buzz, PixelServer (when alive),
 * MGT (transfer.it -> MEGA), Watch Online (only if not a duplicate),
 * HubDrive Direct/Instant Download (r2.dev, or the ddl3.*.workers.dev Google Drive
 * proxy - verified: video/matroska, 206 range support, no headers needed),
 * T3 (t3dl.php -> 302 -> signed R2 mkv; the 10Gbps successor),
 * Server : 10Gbps + Google/googleusercontent links (resolving the redirect chain).
 * Dropped: Telegram, ZipDisk,
 * TBOX (new server - every delivery is a deflate .zip wrap, even single .mkv files
 * arrive as .mkv.zip with Content-Type application/x-zip -> not playable).
 */
object Resolver4K {
    val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )

    private const val DEAD_PIXEL = "negn6f"
    private const val MEGA_API = "https://g.api.mega.co.nz/cs"

    /** "PSYREN.S01E01...1080p...H.265..." -> "1080p H265" */
    fun label(fileName: String): String {
        val q = Regex("(2160p|1440p|1080p|720p|576p|480p|360p)", RegexOption.IGNORE_CASE).find(fileName)?.value?.lowercase()
            ?: if (Regex("(?i)\\b4K\\b|UHD").containsMatchIn(fileName)) "2160p" else null
        val codec = when {
            Regex("(?i)H\\.?265|x265|HEVC").containsMatchIn(fileName) -> "H265"
            Regex("(?i)H\\.?264|x264|AVC").containsMatchIn(fileName) -> "H264"
            Regex("(?i)AV1").containsMatchIn(fileName) -> "AV1"
            else -> null
        }
        return listOfNotNull(q, codec).joinToString(" ").ifBlank { "Video" }
    }

    private fun b64(s: String): String {
        val clean = s.trim().replace("-", "+").replace("_", "/")
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun rot13(s: String): String = buildString(s.length) {
        for (c in s) append(
            when (c) {
                in 'a'..'z' -> 'a' + (c - 'a' + 13) % 26
                in 'A'..'Z' -> 'A' + (c - 'A' + 13) % 26
                else -> c
            }
        )
    }

    /** greenmotors redirect page -> hubcloud / hubdrive url */
    private suspend fun decodeGreen(url: String, mainUrl: String): String? {
        val body = app.get(url, headers = ua, referer = "$mainUrl/").text
        val o = Regex("s\\('o','([^']+)'").find(body)?.groupValues?.get(1) ?: return null
        val json = b64(rot13(b64(b64(o))))
        val target = JSONObject(json).optString("o").ifBlank { return null }
        return b64(target)
    }

    private fun driveId(url: String): String =
        Regex("/(?:drive|file)/([A-Za-z0-9]+)").find(url)?.groupValues?.get(1) ?: url

    /** scheme + host of a url, falls back to the input on parse errors */
    private fun baseUrl(url: String): String = try {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}"
    } catch (_: Exception) {
        url
    }

    /** Follows a redirect chain (max 7 hops) to the final url */
    private suspend fun resolveFinalUrl(startUrl: String): String? {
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

    /** local utc offset in the site's format, e.g. "+6.00" / "-5.30" */
    private fun tzHeader(): String {
        val minutes = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        val sign = if (minutes < 0) "-" else "+"
        val abs = kotlin.math.abs(minutes)
        return "$sign${abs / 60}." + "%02d".format(abs % 60)
    }

    suspend fun resolve(
        link: String,
        label: String,
        mainUrl: String,
        seenDrives: MutableSet<String>,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        var target = when {
            link.contains("hubcloud") || link.contains("hubdrive") -> link
            else -> decodeGreen(link, mainUrl) ?: return
        }

        if (target.contains("hubdrive")) {
            // one fetch feeds both paths: the instant download id and the hubcloud link
            val page = app.get(target, headers = ua)
            val hubcloud = page.document.select("a[href*=hubcloud]").map { it.attr("href") }
                .firstOrNull { it.contains("/drive/") }
            runCatching { hubDriveInstant(page.url, page.document.selectFirst("#down-id")?.text()?.trim(), label, seenUrls, callback) }
            target = hubcloud ?: return
        }
        if (!target.contains("hubcloud")) return
        if (!seenDrives.add(driveId(target))) return

        val drivePage = app.get(target, headers = ua)
        val driveUrl = drivePage.url
        val html = drivePage.text
        val gamer = drivePage.document.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
            ?: Regex("var url\\s*=\\s*'([^']+)'").find(html)?.groupValues?.get(1)
            ?: return
        val gamerPage = app.get(gamer, headers = ua, referer = driveUrl)
        val doc = gamerPage.document
        // The static markup only holds the dead placeholder pixeldrain.dev/u/negn6f.
        // The live link is injected by JS:
        //   var pxl = "https://pixeldrain.dev/u/<realId>";
        //   document.getElementById("pxl-1").href = pxl;
        val jsPixel = parseJsPixel(gamerPage.text)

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
            // ZipDisk = .mkv.zip archive, not playable
            if (text.contains("ZipDisk", true) || href.substringBefore("?").endsWith(".zip", true)) continue
            // TBOX = deflate .zip wrap around the file (verified: single .mkv arrives as
            // .mkv.zip, Content-Type application/x-zip) -> not playable in ExoPlayer
            if (text.contains("TBOX", true) || href.contains("/drive/zd/", true)) continue
            // dead pixeldrain look-alike proxy on hubcloud itself
            if (href.contains("pixel.hubcloud")) continue
            runCatching {
                when {
                    // T3 = the new fast server (10Gbps successor): t3dl.php 302s to a
                    // signed R2 mkv that plays with no headers (verified range support)
                    text.contains("T3", true) || href.contains("t3dl.php", true) ->
                        t3(href, label, seenUrls, callback)

                    // Server : 10Gbps -> gpdl/google redirect chain -> direct url
                    text.contains("10Gbps", true) || href.contains("gpdl", true) ->
                        tenGbps(href, label, seenUrls, callback)

                    // direct Google Drive / googleusercontent links (10Gbps target)
                    href.contains("drive.google", true) || href.contains("googleusercontent", true) ->
                        gdrive(href, label, seenUrls, callback)

                    text.contains("FSLv2", true) -> emit("FSLv2", label, href, null, seenUrls, callback)
                    text.contains("FSL", true) -> emit("FSL", label, href, null, seenUrls, callback)
                    text.contains("Buzz", true) -> buzz(href, label, seenUrls, callback)
                    text.contains("MGT", true) || href.contains("transfer.it", true) ->
                        mgt(href, label, seenUrls, callback)
                    // Pixel before "Download File": the button can be a pixeldrain link too
                    text.contains("Pixel", true) || href.contains("pixeldrain", true) ->
                        pixel(href, label, seenUrls, callback)
                    // Older uploads: "Download File [1.07 GB]" = direct workers.dev mkv (206, no headers needed)
                    text.contains("Download File", true) -> emit("HubCloud", label, href, null, seenUrls, callback)
                    text.startsWith("Watch", true) -> watch(href, label, seenUrls, callback)
                }
            }
        }
    }

    /**
     * hubdrive.blog/file/N "Direct/Instant Download" button. The page POSTs the file id to
     * ajax.php?ajax=direct-download and answers a /dl/ landing url; that page's
     * "Try Instant Start" / "Download Here [size]" buttons hold the real url - either a
     * pub-*.r2.dev signed file, or (new) a ddl3.*.workers.dev Google Drive proxy
     * (b64 drive id + token; verified: serves video/x-matroska with 206 range support
     * and no extra headers). The ajax data.gd field keeps a raw-id workers.dev url that
     * answers 500, so the /dl/ page is the source of truth.
     */
    private suspend fun hubDriveInstant(
        fileUrl: String,
        downId: String?,
        label: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = downId?.takeIf { it.isNotBlank() }
            ?: Regex("/file/([A-Za-z0-9]+)").find(fileUrl)?.groupValues?.get(1)
            ?: return
        val res = app.post(
            "${baseUrl(fileUrl)}/ajax.php?ajax=direct-download",
            headers = ua + mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "X-Tz" to tzHeader(),
                "Referer" to fileUrl
            ),
            data = mapOf("id" to id)
        )
        val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return
        if (obj.optString("code") != "200") return

        // 1) /dl/ landing page -> Download Here / Try Instant Start
        val dlPath = obj.optString("file")
        if (dlPath.isNotBlank()) runCatching {
            // the /dl/ url carries the file name in b64 (?n=...) - zip packs are not playable.
            // URLDecoder turns base64 '+' into space, so restore it before decoding.
            val fileName = Regex("[?&]n=([^&]+)").find(dlPath)?.groupValues?.get(1)
                ?.let {
                    runCatching { b64(java.net.URLDecoder.decode(it, "UTF-8").replace(" ", "+")) }.getOrNull()
                }
            val isZip = fileName?.lowercase()?.endsWith(".zip") == true
            if (!isZip) {
                val dlDoc = app.get(
                    baseUrl(fileUrl) + dlPath,
                    headers = ua,
                    referer = fileUrl
                ).document
                for (a in dlDoc.select("a[href]")) {
                    val h = a.attr("abs:href").ifBlank { a.attr("href") }
                    if (!h.startsWith("http") || h.contains("hubdrive.blog")) continue
                    val text = a.text().trim()
                    val isDlButton = text.startsWith("Download Here", true) ||
                        text.startsWith("Try Instant", true)
                    val isKnownHost = h.contains("workers.dev", true) ||
                        h.contains(".r2.dev", true) ||
                        h.contains("r2.cloudflarestorage.com", true) ||
                        h.contains("data.gd", true)
                    if (!isDlButton && !isKnownHost) continue
                    val server = if (h.contains("workers.dev", true)) "HubDrive GDrive" else "HubDrive"
                    emit(server, label, h, null, seenUrls, callback)
                }
            }
        }

        // 2) legacy fallback: data.gd direct http file (signed R2 / data.gd)
        val gd = obj.optJSONObject("data")?.optString("gd").orEmpty()
        if (gd.startsWith("http") && !gd.contains("googleusercontent") && !gd.contains("drive.google")) {
            emit("HubDrive", label, gd, null, seenUrls, callback)
        }
    }

    /**
     * gamerxyt hides the real pixeldrain url in JS. The static markup only contains the
     * dead placeholder (pixeldrain.dev/u/negn6f) and the browser replaces it with:
     *   var pxl = "https://pixeldrain.dev/u/REALID";
     *   document.getElementById("pxl-1").href = pxl;
     * Reading only the static href makes every PixelServer button look dead.
     * Returns: element id -> live url, plus "pxl" -> live url as generic fallback.
     */
    private fun parseJsPixel(html: String): Map<String, String> {
        val vars = HashMap<String, String>()
        Regex("""var\s+([A-Za-z_][\w]*)\s*=\s*["']([^"']+)["']""").findAll(html).forEach {
            vars[it.groupValues[1]] = it.groupValues[2]
        }
        val out = HashMap<String, String>()
        // var pxl = "https://pixeldrain.dev/u/REALID" (also pxl1, pxl2, ...)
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

    private suspend fun emit(
        server: String,
        label: String,
        url: String,
        referer: String?,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!seenUrls.add(url)) return
        // pixel quality stays out of the display name - Cloudstream renders it
        // itself from the quality field, like every other source of this repo
        val display = Regex("""\d{3,4}[pP]\s*""").replace(label, "").trim().ifBlank { "Video" }
        callback(
            newExtractorLink(server, "$server · $display", url, ExtractorLinkType.VIDEO) {
                this.quality = getQualityFromName(label)
                if (referer != null) this.referer = referer
            }
        )
    }

    /** Watch Online = play4u.pages.dev/?u=b64(url) (hbplay successor). Usually the same FSL url -> skipped as duplicate. googleusercontent decodes die with 403. */
    private suspend fun watch(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val u = Regex("[?&]u=([^&]+)").find(href)?.groupValues?.get(1) ?: return
        val real = runCatching { b64(URLDecoder.decode(u, "UTF-8")) }.getOrNull() ?: return
        if (!real.startsWith("http") || real.contains("googleusercontent")) return
        emit("Watch", label, real, null, seenUrls, callback)
    }

    /**
     * T3 Server (new, the 10Gbps successor): hubcloud /drive/t3dl.php?id=<driveId> answers
     * 302 with a signed R2 url to the real file (verified: .mkv, Accept-Ranges, no referer
     * needed). Works for both GET and HEAD.
     */
    private suspend fun t3(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val direct = resolveFinalUrl(href) ?: return
        // resolveFinalUrl returns the input when there was no Location - that means the
        // server answered an error page, nothing to play
        if (direct == href || !direct.startsWith("http")) return
        emit("T3", label, direct, null, seenUrls, callback)
    }

    /**
     * Server : 10Gbps (hubcloud's Google-backed server; disabled site-wide at the time of
     * writing, re-enabled here): follow the redirect chain and keep the final direct url.
     * Some chains land on a wrapper page whose url keeps the target in a link= param.
     */
    private suspend fun tenGbps(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        var redirect = resolveFinalUrl(href) ?: href
        if (redirect.contains("link=")) {
            val raw = redirect.substringAfter("link=")
            redirect = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        if (!redirect.startsWith("http")) return
        emit("10Gbps", label, redirect, null, seenUrls, callback)
    }

    /**
     * Direct Google links on the buttons (10Gbps target): googleusercontent urls stream as-is;
     * drive.google.com file links become the drive.usercontent download endpoint.
     */
    private suspend fun gdrive(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val url = if (href.contains("drive.google", true)) {
            val id = Regex("/file/d/([A-Za-z0-9_-]+)").find(href)?.groupValues?.get(1)
                ?: Regex("[?&]id=([A-Za-z0-9_-]+)").find(href)?.groupValues?.get(1)
            if (id != null) "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t" else href
        } else {
            href
        }
        emit("GDrive", label, url, null, seenUrls, callback)
    }

    /** pixeldrain.dev/u/ID -> api/file/ID (skip dead placeholder negn6f) */
    private suspend fun pixel(
        href: String,
        label: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        if (href.contains("pixel.hubcloud", ignoreCase = true)) return

        val id = Regex("""/(?:u|file)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.get(1)
            ?: return

        if (id.equals(DEAD_PIXEL, ignoreCase = true)) return  // negn6f

        val host = when {
            href.contains("pixeldrain.com", ignoreCase = true) -> "https://pixeldrain.com"
            else -> "https://pixeldrain.dev"
        }

        val infoRes = try {
            app.get(
                "$host/api/file/$id/info",
                headers = ua + mapOf("Accept" to "application/json")
            )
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

        // Actual video URL (verified)
        val streamUrl = "$host/api/file/$id"

        emit(
            server = "Pixel",
            label = label,
            url = streamUrl,
            referer = "$host/",
            seenUrls = seenUrls,
            callback = callback
        )
    }

    // ─────────────────────────────────────────────────────────────
    // Buzz  (fuckingfast.net/<id>, buzzheavier file family)
    // ─────────────────────────────────────────────────────────────

    private val BUZZ_FILE_ID = Regex("""([a-z0-9]{8,20})/?(?:\?[^/]*)?$""", RegexOption.IGNORE_CASE)
    private val BUZZ_MEDIA = Regex("""\.(mkv|mp4|avi|webm|m4v|ts)(\?|$)""", RegexOption.IGNORE_CASE)

    private fun buzzFileId(url: String): String {
        return url.trimEnd('/').substringAfterLast('/')
            .takeIf { it.matches(BUZZ_FILE_ID) }
            ?: BUZZ_FILE_ID.find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/')
    }

    /**
     * Cloudflare guards the file page, so the first request runs through CloudflareKiller.
     * The page's htmx button carries the tokenized download url; the same url asked with
     * HX-Request:true answers an HX-Redirect header holding the direct CDN link
     * (ts.buzzheavier.com/d/...).
     */
    private suspend fun buzz(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        try {
            val base = runCatching { baseUrl(resolveFinalUrl(href) ?: href) }
                .getOrDefault("https://fuckingfast.net")

            // pass Cloudflare on the file page
            val cf = CloudflareKiller()
            val page = runCatching {
                app.get("$base/${buzzFileId(href)}", interceptor = cf, timeout = 60).text
            }.getOrElse {
                app.get("$base/${buzzFileId(href)}", timeout = 60).text
            }

            // the page's htmx button carries the tokenized download url
            val hxGet = Regex("""<a[^>]*hx-get=["']([^"']*download[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(page)?.groupValues?.get(1)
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
                emit("Buzz", label, direct, null, seenUrls, callback)
                return
            }

            // some deployments answer with the link in the body instead
            Regex("""https?://[^\s"'<>]+""").findAll(res.text)
                .map { it.value }
                .firstOrNull { it.contains("download", true) || BUZZ_MEDIA.containsMatchIn(it) }
                ?.let { emit("Buzz", label, it, null, seenUrls, callback) }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    // ─────────────────────────────────────────────────────────────
    // MGT  (transfer.it/t/<id> - MEGA backed)
    // ─────────────────────────────────────────────────────────────

    /**
     * transfer.it/t/<id> "Download [MGT Server]". The transfer's file list comes from the
     * MEGA api (cs?x=<id>, command f); the file node handle then goes into
     * cs/g?x=<id>&n=<node>&fn=... which 302s to a signed userstorage.mega.co.nz url -
     * a plain file (no client side crypto) with range support, so ExoPlayer plays it.
     */
    private suspend fun mgt(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val xh = href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() } ?: return

        val nodes = runCatching {
            val res = app.post(
                "$MEGA_API?x=$xh",
                headers = mapOf("Content-Type" to "application/json"),
                requestBody = """[{"a":"f","c":1,"r":1}]""".toRequestBody("application/json".toMediaType())
            )
            JSONArray(res.text).optJSONObject(0)?.optJSONArray("f")
        }.getOrNull() ?: return

        // t == 0 marks file nodes; the biggest file is the video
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
            headers = ua + mapOf("Referer" to "https://transfer.it/"),
            allowRedirects = false
        )
        // no referer -> 302 back to the transfer page instead of the file
        val direct = red.headers["Location"] ?: red.headers["location"] ?: return
        if (!direct.startsWith("http") || direct.contains("transfer.it")) return
        emit("MGT", label, direct, null, seenUrls, callback)
    }
}

// ─────────────────────────────────────────────────────────────
// 4K-HDHub page extractor (4khdhub.lol/<slug> - the "AVC | HEVC |
// AV1" / "4K | SDR | HDR | DV | HEVC" buttons of movie + series
// pages link here). Movie pages: every .download-item; series
// pages: every episode's download items. Each raw link then runs
// through the [Resolver4K] chain above.
// ─────────────────────────────────────────────────────────────

open class Hub4k : com.lagradost.cloudstream3.utils.ExtractorApi() {
    override var name = "4K-HDHub"
    override var mainUrl = "4khdhub"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(url, headers = Resolver4K.ua).document
            val seenDrives = java.util.Collections.synchronizedSet(HashSet<String>())
            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

            // movie download cards; every quality / format
            val items = doc.select(".download-item")
            // series pages: episode download items (#episodes)
            val episodeItems = doc.select("#episodes .episode-download-item")
            val files = (items + episodeItems)

            files.amap { item ->
                val fileName = item.selectFirst(".file-title")?.text()?.trim()
                    ?: item.selectFirst(".episode-file-title")?.text()?.trim()
                    ?: item.selectFirst(".download-header")?.ownText()?.trim().orEmpty()
                val label = Resolver4K.label(fileName)
                item.select("a[href]").map { it.attr("href") }
                    .filter { it.startsWith("http") && !it.contains("t.me") }
                    .distinct()
                    .forEach { link ->
                        runCatching { Resolver4K.resolve(link, label, url, seenDrives, seenUrls, callback) }
                    }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}
