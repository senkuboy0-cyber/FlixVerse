package com.hdhub4u

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Resolver4K: the ONLY place that handles 4KHdHub (4khdhub.lol / 4khdhub.one) links.
 *
 * Chain (verified against the live pages):
 *   4khdhub.lol/<slug>            -> page download items (movie) / episode items (series)
 *   each item's greenmotors button -> s('o','...') payload:
 *        b64 -> b64 -> rot13 -> b64 -> JSON {w, l, o: b64(target)}
 *   target = hubcloud.<tld>/drive/<id> OR hubdrive.blog/file/<id>
 *   hubdrive file page also links the inner hubcloud drive/box (both are used)
 *   hubcloud drive page -> gamerxyt.com/hubcloud.php -> server buttons
 *
 * The greenmotors id MUST be url-encoded (+ signs survive the query string;
 * a raw '+' arrives as a space and the site answers "Failed to decode link").
 *
 * Every video URL extracted from a 4KHdHub link is emitted through the
 * provider's loadLinks callback with the "4KHdHub • " display prefix.
 */
object Resolver4K {
    const val PREFIX = "4KHdHub • "

    /** every link family this resolver accepts as its own input */
    private val SELF_HOST = Regex("""(?i)^https?://(?:[a-z0-9.-]*\.)?4khdhub\.(?:lol|one|com|net|in)/""")

    val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )

    private const val DEAD_PIXEL = "negn6f"
    private const val MEGA_API = "https://g.api.mega.co.nz/cs"

    /** true only for 4khdhub links - this resolver handles nothing else */
    fun is4k(url: String): Boolean = SELF_HOST.containsMatchIn(url)

    /** label for one file: quality + codec, e.g. "2160p H265" */
    fun label(fileName: String): String {
        val q = Regex("(2160p|1440p|1080p|720p|576p|480p|360p)", RegexOption.IGNORE_CASE).find(fileName)?.value?.lowercase()
            ?: if (Regex("(?i)\\b4K\\b|UHD").containsMatchIn(fileName)) "2160p" else null
        val codec = when {
            Regex("(?i)H\\.?265|x265|HEVC").containsMatchIn(fileName) -> "H265"
            Regex("(?i)H\\.?264|x264|AVC").containsMatchIn(fileName) -> "H264"
            Regex("(?i)AV1").containsMatchIn(fileName) -> "AV1"
            else -> null
        }
        val multi = if (Regex("(?i)MULT[1Ii]|MULTI[-_.\\s]?AUDIO").containsMatchIn(fileName)) "MULTi" else null
        return listOfNotNull(q, multi, codec).joinToString(" ").ifBlank { "Video" }
    }

    private fun b64d(s: String): String {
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

    private fun baseUrl(url: String): String = try {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}"
    } catch (_: Exception) {
        url
    }

    /** Follows a redirect chain (max 7 hops) to the final url */
    private suspend fun resolveFinalUrl(startUrl: String, referer: String? = null): String? {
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

    /** local utc offset in the site's format, e.g. "+6.00" / "-5.30" */
    private fun tzHeader(): String {
        val minutes = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        val sign = if (minutes < 0) "-" else "+"
        val abs = kotlin.math.abs(minutes)
        return "$sign${abs / 60}." + "%02d".format(abs % 60)
    }

    // ─────────────────────────────────────────────────────────────
    // greenmotors mediator
    // ─────────────────────────────────────────────────────────────

    /**
     * greenmotors.<tld>/?id=<B64> page stores s('o', payload) where
     *   payload = b64 -> b64 -> rot13 -> b64 -> JSON {w, l, o}
     *   JSON.o = b64(target url - hubcloud drive or hubdrive file)
     * The id parameter carries '+' characters, so it is url-encoded before
     * the request.
     */
    private suspend fun decodeGreen(url: String, mainUrl: String): String? {
        val id = Regex("""[?&]id=([^&]+)""").find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
        if (id.isNullOrBlank()) return null
        // restore '+' that a site href may have lost, then re-encode properly
        val rawId = id.replace(" ", "+")
        val full = if (url.contains("id=")) {
            url.substringBefore("id=") + "id=" + URLEncoder.encode(rawId, "UTF-8")
        } else {
            "$url?id=${URLEncoder.encode(rawId, "UTF-8")}"
        }
        val body = runCatching {
            app.get(full, headers = ua, referer = "$mainUrl/").text
        }.getOrNull() ?: return null
        val o = Regex("""s\('o','([^']+)'""").find(body)?.groupValues?.get(1) ?: return null
        return runCatching {
            val json = b64d(rot13(b64d(b64d(o))))
            val target = JSONObject(json).optString("o")
            if (target.isBlank()) null else b64d(target)
        }.getOrNull()
    }

    /**
     * one raw 4khdhub item link -> its real target urls:
     * greenmotors -> hubcloud drive | hubdrive file (decoded).
     */
    private suspend fun targets(link: String, mainUrl: String): List<String> = when {
        link.contains("greenmotors", true) ->
            decodeGreen(link, mainUrl)?.let { listOf(it) } ?: emptyList()
        else -> listOf(link)
    }

    /**
     * hubdrive.blog/file/<id> page -> the inner hubcloud drive/box url.
     * (The instant download part is handled by hubDriveInstant.)
     */
    private suspend fun hubDriveInnerCloud(url: String): String? {
        val doc = app.get(url, headers = ua).document
        return doc.select("a[href]").mapNotNull { a ->
            a.attr("abs:href").ifBlank { a.attr("href") }
        }.firstOrNull { Regex("""(?i)hubcloud\.[a-z]+/(?:drive|box)/""").containsMatchIn(it) }
    }

    // ─────────────────────────────────────────────────────────────
    // hubcloud drive page -> gamerxyt server buttons
    // ─────────────────────────────────────────────────────────────

    /** stable dedupe key of a hubcloud/hubdrive target: its id */
    private fun targetKey(url: String): String {
        val id = Regex("""/(?:drive|file|box)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        val host = Regex("""https?://([^/]+)""").find(url)?.groupValues?.get(1)?.lowercase()
            ?.substringBefore(".")
        return if (id != null && host != null) "$host/$id" else url.trimEnd('/').lowercase()
    }

    /**
     * Resolve ONE hubcloud/hubdrive target from a 4khdhub item and emit every
     * playable video url (with the "4KHdHub • " prefix).
     */
    private suspend fun resolveTarget(
        target: String,
        fileName: String,
        pageUrl: String,
        seenKeys: MutableSet<String>,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val label = label(fileName)

        // hubdrive file page -> inner hubcloud (drive or box) + its own direct links
        if (Regex("""(?i)hubdrive\.""").containsMatchIn(target)) {
            if (!seenKeys.add("hd/${targetKey(target)}")) return
            // 1) the hubdrive instant download links
            runCatching { hubDriveInstant(target, label, seenUrls, callback) }
            // 2) the inner hubcloud drive/box
            val inner = runCatching { hubDriveInnerCloud(target) }.getOrNull()
            if (inner != null && seenKeys.add(targetKey(inner))) {
                runCatching { hubCloudServers(inner, label, seenUrls, callback) }
            }
            return
        }

        if (Regex("""(?i)hubcloud\.""").containsMatchIn(target)) {
            if (!seenKeys.add(targetKey(target))) return
            runCatching { hubCloudServers(target, label, seenUrls, callback) }
        }
    }

    /** hubcloud /drive/<id> or /box/<id> -> the playable servers of the file */
    private suspend fun hubCloudServers(
        url: String,
        label: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val drivePage = app.get(url, headers = ua)
        val html = drivePage.text
        // /drive/: "Generate Direct Download Link" (a#download or var url);
        // /box/: a "Generate Direct Download Link" anchor with a token link
        val buttonsDoc = when {
            url.contains("/box/", true) -> {
                // the box page's generate link carries the tokenized page itself
                val generate = drivePage.document.selectFirst("a#download")
                    ?: drivePage.document.select("a[href]").firstOrNull {
                        it.text().contains("Generate", true) && it.attr("href").startsWith("http")
                    }
                if (generate != null) {
                    runCatching { app.get(generate.attr("href"), headers = ua, referer = drivePage.url).document }
                        .getOrDefault(drivePage.document)
                } else drivePage.document
            }
            else -> {
                val gamer = drivePage.document.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
                    ?: Regex("""var url\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
                    ?: return
                app.get(gamer, headers = ua, referer = drivePage.url).document
            }
        }

        // gamerxyt hides the real pixeldrain url in JS
        val jsPixel = parseJsPixel(buttonsDoc.toString())

        val buttons = buttonsDoc.select("a.btn[href], a[href]").map { btn ->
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
            // TBOX = deflate .zip wrap -> not playable
            if (text.contains("TBOX", true) || href.contains("/drive/zd/", true)) continue
            if (href.contains("pixel.hubcloud")) continue
            runCatching {
                when {
                    href.contains("gofile", true) ->
                        goFile(href, callback)

                    text.contains("T3", true) || href.contains("t3dl.php", true) ->
                        t3(href, label, seenUrls, callback)

                    text.contains("10Gbps", true) || href.contains("gpdl", true) ->
                        tenGbps(href, label, seenUrls, callback)

                    href.contains("drive.google", true) || href.contains("googleusercontent", true) ->
                        gdrive(href, label, seenUrls, callback)

                    text.contains("FSLv2", true) -> emit("FSLv2", label, href, null, seenUrls, callback)
                    text.contains("FSL", true) -> emit("FSL", label, href, null, seenUrls, callback)
                    text.contains("Buzz", true) -> buzz(href, label, seenUrls, callback)
                    text.contains("MGT", true) || href.contains("transfer.it", true) ->
                        mgt(href, label, seenUrls, callback)
                    text.contains("Pixel", true) || href.contains("pixeldrain", true) ->
                        pixel(href, label, seenUrls, callback)
                    text.contains("Download File", true) -> emit("HubCloud", label, href, null, seenUrls, callback)
                    text.startsWith("Watch", true) -> watch(href, label, seenUrls, callback)
                }
            }
        }
    }

    /**
     * gamerxyt hides the real pixeldrain url in JS:
     *   var pxl = "https://pixeldrain.dev/u/REALID";
     *   document.getElementById("pxl-1").href = pxl;
     * Returns element id -> live url plus "pxl" -> live url fallback.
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
        Regex("""getElementById\(\s*["']([^"']+)["']\s*\)\s*\.\s*href\s*=\s*([A-Za-z_][\w]*)""")
            .findAll(html).forEach { m ->
                vars[m.groupValues[2]]?.let { out[m.groupValues[1]] = it }
            }
        Regex("""getElementById\(\s*["']([^"']+)["']\s*\)\s*\.\s*href\s*=\s*["']([^"']+)["']""")
            .findAll(html).forEach { m -> out[m.groupValues[1]] = m.groupValues[2] }
        return out
    }

    // ─────────────────────────────────────────────────────────────
    // Server button handlers (same families as the main extractors)
    // ─────────────────────────────────────────────────────────────

    private suspend fun emit(
        server: String,
        label: String,
        url: String,
        referer: String?,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!seenUrls.add(url)) return
        callback(
            newExtractorLink("$PREFIX$server", "$PREFIX$server${if (label.isNotBlank()) " · $label" else ""}", url, ExtractorLinkType.VIDEO) {
                this.quality = getIndexQuality(label)
                if (referer != null) this.referer = referer
            }
        )
    }

    /** Watch Online = play4u.pages.dev/?u=b64(url) */
    private suspend fun watch(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val u = Regex("[?&]u=([^&]+)").find(href)?.groupValues?.get(1) ?: return
        val real = runCatching { b64d(URLDecoder.decode(u, "UTF-8")) }.getOrNull() ?: return
        if (!real.startsWith("http") || real.contains("googleusercontent")) return
        emit("Watch", label, real, null, seenUrls, callback)
    }

    private suspend fun t3(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val direct = resolveFinalUrl(href) ?: return
        if (direct == href || !direct.startsWith("http")) return
        emit("T3", label, direct, null, seenUrls, callback)
    }

    private suspend fun tenGbps(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        var redirect = resolveFinalUrl(href) ?: href
        if (redirect.contains("link=")) {
            val raw = redirect.substringAfter("link=")
            redirect = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        if (!redirect.startsWith("http")) return
        emit("10Gbps", label, redirect, null, seenUrls, callback)
    }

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
    private suspend fun pixel(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        if (href.contains("pixel.hubcloud", ignoreCase = true)) return
        val id = Regex("""/(?:u|file)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.get(1) ?: return
        if (id.equals(DEAD_PIXEL, ignoreCase = true)) return
        val host = if (href.contains("pixeldrain.com", ignoreCase = true)) "https://pixeldrain.com" else "https://pixeldrain.dev"
        val infoRes = try {
            app.get("$host/api/file/$id/info", headers = ua + mapOf("Accept" to "application/json"))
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
        emit("Pixel", label, "$host/api/file/$id", "$host/", seenUrls, callback)
    }

    /** gofile.io/d/<code> -> guest-account api flow */
    private suspend fun goFile(url: String, callback: (ExtractorLink) -> Unit) {
        val code = Regex("""/d/([A-Za-z0-9]{4,})""").find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: return
        val token = app.post(
            "https://api.gofile.io/accounts",
            headers = mapOf("Content-Type" to "application/json"),
            json = emptyMap<String, String>(),
            timeout = 60
        ).parsedSafe<Map<String, Any?>>()
            ?.let { (it["data"] as? Map<*, *>)?.get("token") as? String }
            ?: return
        val bucket = System.currentTimeMillis() / 1000 / 14400L
        val wt = sha256Hex("${com.lagradost.cloudstream3.USER_AGENT}::en-US::$token::$bucket::12af056dacea0b")
        val res = app.get(
            "https://api.gofile.io/contents/$code?page=1&pageSize=100&sortField=name&sortDirection=1",
            headers = mapOf(
                "Authorization" to "Bearer $token",
                "X-Website-Token" to wt,
                "X-BL" to "en-US"
            ),
            timeout = 60
        )
        val tree = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readTree(res.text)
        if (tree.get("status")?.asText() != "ok") return
        val children = tree.get("data")?.get("children") ?: return
        val seen = HashSet<String>()
        if (children.isObject) {
            children.fields().forEach { (_, child) ->
                val link = child.get("link")?.asText() ?: return@forEach
                val name = child.get("name")?.asText().orEmpty()
                if (link.startsWith("http")) {
                    emit("GoFile", label(name), link, null, seen, callback)
                }
            }
        }
    }

    /** hex sha-256 of a utf-8 string */
    private fun sha256Hex(input: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ───────── Buzz (fuckingfast.net, buzzheavier family) ─────────

    private val BUZZ_FILE_ID = Regex("""([a-z0-9]{8,20})/?(?:\?[^/]*)?$""", RegexOption.IGNORE_CASE)
    private val BUZZ_MEDIA = Regex("""\.(mkv|mp4|avi|webm|m4v|ts)(\?|$)""", RegexOption.IGNORE_CASE)

    private fun buzzFileId(url: String): String {
        return url.trimEnd('/').substringAfterLast('/')
            .takeIf { it.matches(BUZZ_FILE_ID) }
            ?: BUZZ_FILE_ID.find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/')
    }

    private suspend fun buzz(href: String, label: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        try {
            val base = runCatching { baseUrl(resolveFinalUrl(href) ?: href) }
                .getOrDefault("https://fuckingfast.net")
            val cf = com.lagradost.cloudstream3.network.CloudflareKiller()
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
                emit("Buzz", label, direct, null, seenUrls, callback)
                return
            }
            Regex("""https?://[^\s"'<>]+""").findAll(res.text)
                .map { it.value }
                .firstOrNull { it.contains("download", true) || BUZZ_MEDIA.containsMatchIn(it) }
                ?.let { emit("Buzz", label, it, null, seenUrls, callback) }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    // ───────── MGT (transfer.it/t/<id> - MEGA backed) ─────────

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
        val direct = red.headers["Location"] ?: red.headers["location"] ?: return
        if (!direct.startsWith("http") || direct.contains("transfer.it")) return
        emit("MGT", label, direct, null, seenUrls, callback)
    }

    // ─────────────────────────────────────────────────────────────
    // HubDrive instant download (ajax.php direct-download flow)
    // ─────────────────────────────────────────────────────────────

    /**
     * hubdrive.blog/file/N "Direct/Instant Download": POST the file id to
     * ajax.php?ajax=direct-download -> /dl/ landing page whose "Try Instant
     * Start" / "Download Here [size]" buttons hold the real url (pub-*.r2.dev
     * or a ddl3.*.workers.dev Google Drive proxy).
     */
    private suspend fun hubDriveInstant(
        fileUrl: String,
        label: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = Regex("/file/([A-Za-z0-9]+)").find(fileUrl)?.groupValues?.get(1) ?: return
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

        val dlPath = obj.optString("file")
        if (dlPath.isNotBlank()) runCatching {
            // the /dl/ url carries the file name in b64 (?n=...); zips are not playable
            val fileName = Regex("[?&]n=([^&]+)").find(dlPath)?.groupValues?.get(1)
                ?.let { runCatching { b64d(URLDecoder.decode(it, "UTF-8").replace(" ", "+")) }.getOrNull() }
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

        // legacy fallback: data.gd direct http file
        val gd = obj.optJSONObject("data")?.optString("gd").orEmpty()
        if (gd.startsWith("http") && !gd.contains("googleusercontent") && !gd.contains("drive.google")) {
            emit("HubDrive", label, gd, null, seenUrls, callback)
        }
    }

    // ─────────────────────────────────────────────────────────────
    // Public API used by the provider's loadLinks
    // ─────────────────────────────────────────────────────────────

    /**
     * 4KHdHub MOVIE page: every .download-item's greenmotors/hubcloud/hubdrive
     * link -> video urls (all qualities), each prefixed "4KHdHub • ".
     */
    suspend fun resolveMovie(
        fourkUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!is4k(fourkUrl)) return
        val mirror = if (fourkUrl.contains(".lol/", true)) fourkUrl.replace(".lol/", ".one/", ignoreCase = true)
        else fourkUrl.replace(".one/", ".lol/", ignoreCase = true)
        val doc = runCatching { app.get(fourkUrl, headers = ua).document }.getOrNull()
            ?: runCatching { app.get(mirror, headers = ua).document }.getOrNull()
            ?: return
        val seenKeys = java.util.Collections.synchronizedSet(HashSet<String>())
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

        val items = doc.select(".download-item")
        items.amap { item ->
            val fileName = item.selectFirst(".file-title")?.text()?.trim()
                ?: item.selectFirst(".download-header")?.ownText()?.trim().orEmpty()
            val lbl = label(fileName)
            item.select("a[href]").map { it.attr("href") }
                .filter { it.startsWith("http") && !it.contains("t.me") }
                .distinct()
                .forEach { link ->
                    runCatching {
                        targets(link, fourkUrl).forEach { target ->
                            resolveTarget(target, fileName.ifBlank { lbl }, fourkUrl, seenKeys, seenUrls, callback)
                        }
                    }
                }
        }
    }

    /**
     * 4KHdHub SERIES page: episode number -> that episode's video urls
     * ("4KHdHub • " prefix). Episode number comes from the .badge-psa
     * "Episode-NN" badge (fallback: SxxEyy in the file title). The .one
     * mirror is the retry when .lol fails.
     */
    suspend fun resolveSeriesEpisode(
        fourkUrl: String,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!is4k(fourkUrl)) return false
        val mirror = if (fourkUrl.contains(".lol/", true)) fourkUrl.replace(".lol/", ".one/", ignoreCase = true)
        else fourkUrl.replace(".one/", ".lol/", ignoreCase = true)
        val doc = runCatching { app.get(fourkUrl, headers = ua).document }.getOrNull()
            ?: runCatching { app.get(mirror, headers = ua).document }.getOrNull()
            ?: return false
        val seenKeys = java.util.Collections.synchronizedSet(HashSet<String>())
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        var any = false

        doc.select("#episodes .episode-download-item, .episode-download-item").amap { item ->
            val fileName = item.selectFirst(".episode-file-title")?.text()?.trim().orEmpty()
            val ep = item.selectFirst(".badge-psa")?.text()?.trim()
                ?.let { Regex("(\\d+)").find(it)?.value?.toIntOrNull() }
                ?: Regex("S\\d+E(\\d+)", RegexOption.IGNORE_CASE).find(fileName)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@amap
            if (ep != episode) return@amap
            any = true
            val lbl = label(fileName)
            item.select(".episode-links a[href], a[href]").map { it.attr("href") }
                .filter { it.startsWith("http") && !it.contains("t.me") }
                .distinct()
                .forEach { link ->
                    runCatching {
                        targets(link, fourkUrl).forEach { target ->
                            resolveTarget(target, fileName.ifBlank { lbl }, fourkUrl, seenKeys, seenUrls, callback)
                        }
                    }
                }
        }
        return any
    }
}
