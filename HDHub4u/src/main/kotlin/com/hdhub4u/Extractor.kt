package com.hdhub4u

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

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
 * Format label of a download link: source + MULTi + codec, e.g.
 * "PSYREN.S01E01.1080p.WEB-DL.x265" -> "WEB-DL H265",
 * "...Hindi-Multi.WEB-DL.x265" -> "WEB-DL MULTi H265" (keeps the MULTi
 * variant visibly apart from the plain one at the same quality).
 * Cloudstream renders the pixel quality itself from the link's quality int,
 * so the label never repeats it.
 */
internal fun formatLabel(fileName: String): String {
    val source = when {
        Regex("""(?i)WEB[-_.\s]?DL|WEBDL""").containsMatchIn(fileName) -> "WEB-DL"
        Regex("""(?i)BLU[-_.\s]?RAY|BR[-_.\s]?RIP|BDRIP""").containsMatchIn(fileName) -> "BluRay"
        Regex("""(?i)HDTC|HDCAM|CAMRIP|HDTS|HQ-HDTC""").containsMatchIn(fileName) -> "CAM"
        Regex("""(?i)WEB[-_.\s]?RIP""").containsMatchIn(fileName) -> "WEBRip"
        Regex("""(?i)HDRIP|HD[-_.\s]?RIP""").containsMatchIn(fileName) -> "HDRip"
        else -> null
    }
    val multi = if (Regex("""(?i)MULT[1Ii]|MULTI[-_.\s]?AUDIO""").containsMatchIn(fileName)) "MULTi" else null
    val codec = when {
        Regex("""(?i)H\.?265|x265|HEVC""").containsMatchIn(fileName) -> "H265"
        Regex("""(?i)H\.?264|x264|AVC""").containsMatchIn(fileName) -> "H264"
        Regex("""(?i)AV1""").containsMatchIn(fileName) -> "AV1"
        else -> null
    }
    return listOfNotNull(source, multi, codec).joinToString(" ").ifBlank { "Video" }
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

/** hex sha-256 of a utf-8 string */
internal fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

// ─────────────────────────────────────────────────────────────
// Seal: the watch-online (PA player) stream lock.
//
// Every watch page embeds `window.__PA_PLAY__` where the playable URLs are
// hidden in a sealed object `k = { v: 2, s: salt, c: check, m: maxNonce, b: blob }`:
//
// 1. Find the nonce n in [0, m] whose SHA-256(salt + n) equals the 8 words in `c`.
//    (client-side proof of work, m is usually 150000)
// 2. Derive the key: SHA-256(salt + ":" + nonce + ":" + SECRET)
// 3. Decrypt the blob: XOR every 32-byte block with SHA-256(key + bigEndian32(blockIndex)).
//    The result is a JSON array of [path, value] pairs that patch the play object.
// 4. The patched string values are themselves sealed with a "pa!~" prefix:
//    base64url decode, then XOR with the site seal key.
//
// Also used by the provider to read __PA_PLAY__ / __PA_SERIES__ metadata
// (extractJson).
// ─────────────────────────────────────────────────────────────
object Seal {
    private const val SECRET =
        "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"
    private const val SEAL_KEY = "pa4u-stream-seal-v1"
    private const val SEAL_PREFIX = "pa!~"

    private val mapper = jacksonObjectMapper()

    class Sealed(val salt: String, val check: String, val maxNonce: Int, val blob: String)

    /**
     * Extract a balanced JSON object that starts after `marker`
     * (the first '{' following the marker, e.g. "window.__PA_PLAY__").
     * Handles braces inside strings, so it is safe for inline script blobs.
     */
    fun extractJson(html: String, marker: String): JsonNode? {
        var i = html.indexOf(marker)
        if (i < 0) return null
        i += marker.length
        while (i < html.length && html[i] != '{') i++
        if (i >= html.length) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (j in i until html.length) {
            val c = html[j]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return try {
                                mapper.readTree(html.substring(i, j + 1))
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    fun parseK(k: JsonNode?): Sealed? {
        if (k == null || !k.isObject) return null
        val salt = k.get("s")?.takeIf { it.isTextual }?.asText() ?: return null
        val check = k.get("c")?.takeIf { it.isTextual }?.asText() ?: return null
        val blob = k.get("b")?.takeIf { it.isTextual }?.asText() ?: return null
        val max = k.get("m")?.takeIf { it.isInt }?.asInt(150000) ?: return null
        if (salt.isBlank() || check.isBlank() || blob.isBlank()) return null
        return Sealed(salt, check, max, blob)
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun readIntBE(b: ByteArray, word: Int): Int =
        ((b[word * 4].toInt() and 0xFF) shl 24) or
            ((b[word * 4 + 1].toInt() and 0xFF) shl 16) or
            ((b[word * 4 + 2].toInt() and 0xFF) shl 8) or
            (b[word * 4 + 3].toInt() and 0xFF)

    /** Proof of work: SHA-256(salt + nonce) must equal the words in `check`. */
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
        throw IllegalStateException("HDHub4u: seal nonce not found")
    }

    /** Decrypt the blob into the JSON array of [path, value] patch entries. */
    fun decrypt(sealed: Sealed, nonce: Int): JsonNode? {
        val key = sha256("${sealed.salt}:$nonce:$SECRET".toByteArray(Charsets.UTF_8))
        val blob = try {
            Base64.decode(sealed.blob, Base64.DEFAULT)
        } catch (_: Exception) {
            return null
        }
        val out = ByteArray(blob.size)
        val buf = ByteArray(key.size + 4)
        key.copyInto(buf, 0)
        var offset = 0
        var block = 0
        while (offset < blob.size) {
            buf[key.size] = (block ushr 24).toByte()
            buf[key.size + 1] = (block ushr 16).toByte()
            buf[key.size + 2] = (block ushr 8).toByte()
            buf[key.size + 3] = block.toByte()
            val keystream = sha256(buf)
            val n = minOf(32, blob.size - offset)
            for (j in 0 until n) {
                out[offset + j] = (blob[offset + j].toInt() xor keystream[j].toInt()).toByte()
            }
            offset += 32
            block++
        }
        return try {
            mapper.readTree(out)
        } catch (_: Exception) {
            null
        }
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

    /**
     * Pick the playable stream URL from the decrypted patch entries.
     * Priority: item.video_url, then streams[*].m3u8_url, then any *.hls.
     */
    fun pickStreamUrl(entries: JsonNode?): String? {
        if (entries == null || !entries.isArray) return null
        var primary: String? = null
        var secondary: String? = null
        for (entry in entries) {
            if (!entry.isArray || entry.size() < 2) continue
            val path = entry.get(0)
            val raw = entry.get(1)?.takeIf { it.isTextual }?.asText() ?: continue
            val url = unseal(raw) ?: continue
            if (!url.startsWith("http")) continue
            val leaf = path?.takeIf { it.isArray && path.size() > 0 }?.get(path.size() - 1)?.asText() ?: continue
            val root = if (path.isArray && path.size() > 0) path.get(0).asText() else ""
            if (root == "p" && leaf == "video_url") {
                if (primary == null) primary = url
            } else if (leaf == "m3u8_url" || leaf == "hls" || leaf == "video_url") {
                if (secondary == null) secondary = url
            }
        }
        return primary ?: secondary
    }

    /** Subtitle tracks from the decrypted patch entries (label to url). */
    fun pickSubtitles(entries: JsonNode?): List<Pair<String, String>> {
        if (entries == null || !entries.isArray) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (entry in entries) {
            if (!entry.isArray || entry.size() < 2) continue
            val path = entry.get(0)
            val raw = entry.get(1)?.takeIf { it.isTextual }?.asText() ?: continue
            val url = unseal(raw) ?: continue
            if (!url.startsWith("http")) continue
            if (!url.substringBefore("?").endsWith(".vtt") && !url.substringBefore("?").endsWith(".srt")) continue
            val leaf = path?.takeIf { it.isArray && path.size() > 0 }
                ?.get(path.size() - 1)?.asText().orEmpty()
            val label = leaf.takeIf { it.isNotBlank() && !it.equals("file", true) && !it.equals("url", true) }
                ?: Regex("""([a-zA-Z]{2})\.vtt?$""").find(url)?.groupValues?.get(1)?.uppercase()
                ?: "Sub"
            out.add(label to url)
        }
        return out.distinctBy { it.second }
    }
}

// ─────────────────────────────────────────────────────────────
// HubCloud  (hubcloud.mov /drive/<id> and /box/<id>)
//
// /drive/<id>: page -> "Generate Direct Download Link" (a#download or
//   var url) -> gamerxyt.com/hubcloud.php server buttons. Kept servers:
//   T3 (t3dl.php 302 -> signed R2 mkv), FSL / FSLv2 (signed R2, plays with
//   no headers), Buzz (fuckingfast.net htmx), MGT (transfer.it -> MEGA),
//   Pixel (pixeldrain, live id from JS), Watch Online (play4u b64 wrapper),
//   direct GDrive links. Dropped: Telegram, TBOX (deflate .zip wrap),
//   dead pixeldrain look-alike proxy on hubcloud itself.
// /box/<id>: the page holds the buttons directly (FSLv2, PixelServer, FSL,
//   MGT and the new "Download [Gofile Server]" button, which is dispatched
//   to the GoFile extractor).
// ─────────────────────────────────────────────────────────────

open class HubCloud : ExtractorApi() {
    override var name = "HubCloud"
    override var mainUrl = "hubcloud"
    override val requiresReferer = false

    companion object {
        private const val DEAD_PIXEL = "negn6f"
        private const val MEGA_API = "https://g.api.mega.co.nz/cs"

        /**
         * Emits one link, deduping repeated urls inside the same page.
         * Download links pass a [label] ("WEB-DL 1080p H265") so the player
         * shows which format the file is; watch/iframe links pass none and
         * show the server name only, with the quality label rendered by
         * Cloudstream from the [quality] int parsed out of the file name.
         */
        /**
         * Emits one link. Dedup happens on a PROCESS-WIDE url set: the same
         * file can be reached through several dispatch paths at once (a
         * HubCloud box dispatched directly AND the same box as a HubDrive
         * fallback), and per-page sets would emit its servers twice.
         */
        private val globalSeen = java.util.Collections.synchronizedSet(HashSet<String>())

        internal suspend fun emit(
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
            if (!globalSeen.add(url)) return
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

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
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

    /** hubcloud /box/<id>: the page holds only a "Generate Direct Download
     *  Link" anchor (?t=token); the server buttons live on the page it opens. */
    private suspend fun boxPage(
        url: String,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val page = app.get(url, headers = HubResolver.ua)
        val fileName = page.document.title() ?: ""
        val seenUrls = HashSet<String>()
        // follow the generate link (?t= token); on failure the box page itself
        // is still tried (older boxes can carry the buttons directly)
        val generated = runCatching {
            val genUrl = page.document.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
                ?: page.document.select("a[href]").firstOrNull {
                    it.text().contains("Generate", true) &&
                        it.attr("href").startsWith("http") &&
                        it.attr("href").contains("?t=")
                }?.attr("href")
            genUrl?.let { app.get(it, headers = HubResolver.ua, referer = page.url) }
        }.getOrNull()
        if (generated != null) {
            pageButtons(generated.document, generated.url, fileName, seenUrls, subtitleCallback, callback)
        }
        pageButtons(page.document, page.url, fileName, seenUrls, subtitleCallback, callback)
    }

    /** hubcloud /drive/<id>: page -> gamerxyt hubcloud.php -> server buttons. */
    private suspend fun drivePage(
        url: String,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val drivePage = app.get(url, headers = HubResolver.ua)
        val driveUrl = drivePage.url
        val html = drivePage.text
        val fileName = drivePage.document.title() ?: ""
        val gamer = drivePage.document.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
            ?: Regex("""var url\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
            ?: return
        val gamerPage = app.get(gamer, headers = HubResolver.ua, referer = driveUrl)
        val seenUrls = HashSet<String>()
        pageButtons(gamerPage.document, gamerPage.url, fileName, seenUrls, subtitleCallback, callback)
    }

    /**
     * The shared server-button loop (works for both the gamerxyt page and the
     * box page - same button markup, same server families).
     */
    private suspend fun pageButtons(
        doc: org.jsoup.nodes.Document,
        pageUrl: String,
        fileName: String,
        seenUrls: MutableSet<String>,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // gamerxyt hides the real pixeldrain url in JS: the static markup only
        // contains the dead placeholder (negn6f) and the browser replaces it.
        val jsPixel = parseJsPixel(doc.toString())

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
                    // the new Gofile button (box pages): hand it to the GoFile extractor
                    href.contains("gofile", true) ->
                        OwnExtractors.invoke(href, pageUrl, subtitleCallback, callback)

                    // T3 = fast server: t3dl.php 302s to a signed R2 mkv
                    text.contains("T3", true) || href.contains("t3dl.php", true) ->
                        t3(href, fileName, seenUrls, callback)

                    // Server : 10Gbps -> gpdl/google redirect chain -> direct url
                    text.contains("10Gbps", true) || href.contains("gpdl", true) ->
                        tenGbps(href, fileName, seenUrls, callback)

                    // direct Google Drive / googleusercontent links
                    href.contains("drive.google", true) || href.contains("googleusercontent", true) ->
                        gdrive(href, fileName, seenUrls, callback)

                    text.contains("FSLv2", true) -> emit("FSLv2", fileName, href, null, seenUrls, callback, label = formatLabel(fileName))
                    text.contains("FSL", true) -> emit("FSL", fileName, href, null, seenUrls, callback, label = formatLabel(fileName))
                    text.contains("Buzz", true) -> buzz(href, fileName, seenUrls, callback)
                    text.contains("MGT", true) || href.contains("transfer.it", true) ->
                        mgt(href, fileName, seenUrls, callback)
                    // Pixel before "Download File": the button can be a pixeldrain link too
                    text.contains("Pixel", true) || href.contains("pixeldrain", true) ->
                        pixel(href, fileName, seenUrls, callback)
                    // Older uploads: "Download File [1.07 GB]" = direct workers.dev mkv
                    text.contains("Download File", true) -> emit("HubCloud", fileName, href, null, seenUrls, callback, label = formatLabel(fileName))
                    text.startsWith("Watch", true) -> watch(href, fileName, seenUrls, callback)
                }
            }
        }
    }

    /**
     * gamerxyt hides the real pixeldrain url in JS:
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

    /** Watch Online = play4u.pages.dev/?u=b64(url). googleusercontent decodes die with 403. */
    private suspend fun watch(
        href: String,
        fileName: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val u = Regex("[?&]u=([^&]+)").find(href)?.groupValues?.get(1) ?: return
        val real = runCatching { b64d(URLDecoder.decode(u, "UTF-8")) }.getOrNull() ?: return
        if (!real.startsWith("http") || real.contains("googleusercontent")) return
        emit("Watch", fileName, real, null, seenUrls, callback, label = formatLabel(fileName))
    }

    /** T3: hubcloud /drive/t3dl.php?id= answers 302 with a signed R2 url. */
    private suspend fun t3(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val direct = resolveFinalUrl(href) ?: return
        // resolveFinalUrl returns the input when there was no Location - that
        // means the server answered an error page, nothing to play
        if (direct == href || !direct.startsWith("http")) return
        emit("T3", fileName, direct, null, seenUrls, callback, label = formatLabel(fileName))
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
        emit("10Gbps", fileName, redirect, null, seenUrls, callback, label = formatLabel(fileName))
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
        emit("GDrive", fileName, url, null, seenUrls, callback, label = formatLabel(fileName))
    }

    /** pixeldrain.dev/u/ID -> api/file/ID (skip dead placeholder negn6f) */
    private suspend fun pixel(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        if (href.contains("pixel.hubcloud", ignoreCase = true)) return
        val id = Regex("""/(?:u|file)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.get(1) ?: return
        if (id.equals(DEAD_PIXEL, ignoreCase = true)) return
        val host = if (href.contains("pixeldrain.com", ignoreCase = true)) "https://pixeldrain.com" else "https://pixeldrain.dev"
        val infoRes = try {
            app.get("$host/api/file/$id/info", headers = HubResolver.ua + mapOf("Accept" to "application/json"))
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
        emit("Pixel", fileName, "$host/api/file/$id", "$host/", seenUrls, callback, label = formatLabel(fileName))
    }

    // ───────────────────────── Buzz  (fuckingfast.net, buzzheavier family) ─────────────────────────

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
    private suspend fun buzz(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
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
                emit("Buzz", fileName, direct, null, seenUrls, callback, label = formatLabel(fileName))
                return
            }
            // some deployments answer with the link in the body instead
            Regex("""https?://[^\s"'<>]+""").findAll(res.text)
                .map { it.value }
                .firstOrNull { it.contains("download", true) || BUZZ_MEDIA.containsMatchIn(it) }
                ?.let { emit("Buzz", fileName, it, null, seenUrls, callback, label = formatLabel(fileName)) }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    // ───────────────────────── MGT  (transfer.it/t/<id> - MEGA backed) ─────────────────────────

    /**
     * transfer.it/t/<id>: the transfer's file list comes from the MEGA api
     * (cs?x=<id>, command f); the biggest file node handle goes into
     * cs/g?x=<id>&n=<node>&fn=... which 302s to a signed
     * userstorage.mega.co.nz url - a plain file with range support.
     */
    private suspend fun mgt(href: String, fileName: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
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
            headers = HubResolver.ua + mapOf("Referer" to "https://transfer.it/"),
            allowRedirects = false
        )
        val direct = red.headers["Location"] ?: red.headers["location"] ?: return
        if (!direct.startsWith("http") || direct.contains("transfer.it")) return
        emit("MGT", fileName, direct, null, seenUrls, callback, label = formatLabel(fileName))
    }
}

// ─────────────────────────────────────────────────────────────
// HubDrive  (hubdrive.blog/file/<id>)
//
// The page POSTs the file id to ajax.php?ajax=direct-download and answers a
// /dl/ landing url; that page's "Try Instant Start" / "Download Here [size]"
// buttons hold the real url - a pub-*.r2.dev signed file or a
// ddl3.*.workers.dev Google Drive proxy (b64 drive id + token; serves
// video/x-matroska with 206 range support, no headers needed). The ajax
// data.gd field is kept as a legacy fallback (it can be a raw-id workers.dev
// url that answers 500, so the /dl/ page is the source of truth).
// The HubCloud drive linked on the page is resolved by HubResolver, not here.
// ─────────────────────────────────────────────────────────────

open class HubDrive : ExtractorApi() {
    override var name = "HubDrive"
    override var mainUrl = "hubdrive"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = HubResolver.ua)
            val downId = page.document.selectFirst("#down-id")?.text()?.trim()
            val emitted = hubDriveInstant(page.url, downId, callback)
            // the site itself says on failure: "Please try [Hubcloud Server]" -
            // when the instant download cannot be generated, resolve the
            // HubCloud drive/box the page links (its servers still carry the file)
            if (!emitted) {
                val inner = page.document.select("a[href]").mapNotNull { a ->
                    a.attr("abs:href").ifBlank { a.attr("href") }
                }.firstOrNull { Regex("""(?i)hubcloud\.[a-z]+/(?:drive|box)/""").containsMatchIn(it) }
                if (inner != null) runCatching {
                    OwnExtractors.invoke(inner, url, subtitleCallback, callback)
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /** local utc offset in the site's format, e.g. "+6.00" / "-5.30" */
    private fun tzHeader(): String {
        val minutes = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        val sign = if (minutes < 0) "-" else "+"
        val abs = kotlin.math.abs(minutes)
        return "$sign${abs / 60}." + "%02d".format(abs % 60)
    }

    /**
     * The instant-download flow. Returns true when at least one link was
     * emitted (the caller then skips the HubCloud fallback).
     */
    private suspend fun hubDriveInstant(
        fileUrl: String,
        downId: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = downId?.takeIf { it.isNotBlank() }
            ?: Regex("/file/([A-Za-z0-9]+)").find(fileUrl)?.groupValues?.get(1)
            ?: return false
        val res = app.post(
            "${getBaseUrl(fileUrl)}/ajax.php?ajax=direct-download",
            headers = HubResolver.ua + mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "X-Tz" to tzHeader(),
                "Referer" to fileUrl
            ),
            data = mapOf("id" to id)
        )
        val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return false
        if (obj.optString("code") != "200") return false

        val seenUrls = HashSet<String>()

        // 1) /dl/ landing page -> Download Here / Try Instant Start
        val dlPath = obj.optString("file")
        if (dlPath.isNotBlank()) runCatching {
            // the /dl/ url carries the file name in b64 (?n=...) - zip packs are not playable.
            // URLDecoder turns base64 '+' into space, so restore it before decoding.
            val fileName = Regex("[?&]n=([^&]+)").find(dlPath)?.groupValues?.get(1)
                ?.let {
                    runCatching { b64d(URLDecoder.decode(it, "UTF-8").replace(" ", "+")) }.getOrNull()
                }
            val isZip = fileName?.lowercase()?.endsWith(".zip") == true
            if (!isZip) {
                val dlDoc = app.get(
                    getBaseUrl(fileUrl) + dlPath,
                    headers = HubResolver.ua,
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
                    // GDrive mirrors (workers.dev) show the server name only,
                    // Cloudstream renders the quality; the others carry the format
                    val isGDrive = h.contains("workers.dev", true)
                    val server = if (isGDrive) "HubDrive GDrive" else "HubDrive"
                    HubCloud.emit(
                        server,
                        fileName ?: "",
                        h,
                        null,
                        seenUrls,
                        callback,
                        label = if (isGDrive) null else formatLabel(fileName ?: "")
                    )
                }
            }
        }

        // 2) legacy fallback: data.gd direct http file (signed R2 / data.gd)
        val gd = obj.optJSONObject("data")?.optString("gd").orEmpty()
        if (gd.startsWith("http") && !gd.contains("googleusercontent") && !gd.contains("drive.google")) {
            val fn = obj.optJSONObject("data")?.optString("n").orEmpty()
            HubCloud.emit("HubDrive", fn, gd, null, seenUrls, callback, label = formatLabel(fn))
        }
        return seenUrls.isNotEmpty()
    }
}

// ─────────────────────────────────────────────────────────────
// HubCdn  (hubcdn.club/file/<id> -> 302 hubcdn.wiki/file/<id>)
//
// The file page is a JS redirect: var reurl = "https://inventoryidea.com/?r=<B64>"
// where the base64 payload decodes to
//   https://hubcdn.<tld>/dl/?link=<direct pub-*.r2.dev url>
// The link parameter is the playable file (no headers needed, 206 range).
// The mediator (inventoryidea) is skipped entirely - the target url is
// already inside the payload.
// The club/wiki mirror tlds serve the same page; if one host fails the
// other is tried before giving up.
// ─────────────────────────────────────────────────────────────

open class HubCdn : ExtractorApi() {
    override var name = "HubCdn"
    override var mainUrl = "hubcdn"
    override val requiresReferer = false

    /** file page html; retries the mirror tld (club <-> wiki) once. */
    private suspend fun fetchPage(url: String): String? {
        val first = runCatching { app.get(url, headers = HubResolver.ua).text }.getOrNull()
        if (first != null && Regex("""reurl\s*=""").containsMatchIn(first)) return first
        val alt = if (url.contains(".club/", true)) url.replace(".club/", ".wiki/", ignoreCase = true)
        else url.replace(".wiki/", ".club/", ignoreCase = true)
        if (alt != url) {
            val second = runCatching { app.get(alt, headers = HubResolver.ua).text }.getOrNull()
            if (second != null && Regex("""reurl\s*=""").containsMatchIn(second)) return second
        }
        return first
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // a /dl/ landing url carries the direct link in ?link=
            val direct: String? = if (url.contains("/dl/", true)) {
                Regex("[?&]link=([^&]+)").find(url)?.groupValues?.get(1)
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            } else {
                val html = fetchPage(url) ?: return
                val reurl = Regex("""reurl\s*=\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)
                    ?: return
                val r = Regex("""[?&]r=([^&'" ]+)""").find(reurl)?.groupValues?.get(1) ?: return
                // the payload can arrive url-encoded; decode before base64
                val dlUrl = runCatching { b64d(r) }.getOrNull()
                    ?: runCatching { b64d(URLDecoder.decode(r, "UTF-8")) }.getOrNull()
                    ?: return
                Regex("""[?&]link=([^&]+)""").find(dlUrl)?.groupValues?.get(1)
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            }
            if (direct == null || !direct.startsWith("http")) return

            // the file name for the quality int comes from Content-Disposition;
            // the link shows the server name only, Cloudstream renders the quality
            var fileName = "Video"
            runCatching {
                val head = app.head(direct, headers = HubResolver.ua, timeout = 8000L)
                val cd = head.headers["Content-Disposition"] ?: head.headers["content-disposition"]
                val name = Regex("""filename\*?=(?:UTF-8'')?["']?([^"';]+)""").find(cd.orEmpty())?.groupValues?.get(1)
                if (!name.isNullOrBlank()) fileName = name
            }
            HubCloud.emit("HubCdn", fileName, direct, null, HashSet(), callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// GoFile  (gofile.io/d/<code> - the HubCloud box "Download [Gofile Server]" button)
//
// Guest-account API flow (the website token was rotated, wt.obf.js):
//   1. POST /accounts -> {"data":{"token":..}}
//   2. GET /contents/<code>?page=1&pageSize=100&sortField=name&sortDirection=1
//      with headers Authorization: Bearer <token>, X-Website-Token: wt,
//      X-BL: <language> where
//      wt = sha256("<ua>::<lang>::<accountToken>::<4h-bucket>::<salt>")
//   3. data.children -> each file's "link" (file-<region>.gofile.io/download/web/...)
//      needs the accountToken cookie to download, so it is emitted with a
//      Cookie header.
// ─────────────────────────────────────────────────────────────

open class GoFile : ExtractorApi() {
    override var name = "GoFile"
    override var mainUrl = "gofile.io"
    override val requiresReferer = false

    companion object {
        // the site's wt.obf.js secret (verified against generateWT)
        private const val WT_SALT = "12af056dacea0b"
        private const val WT_LANG = "en-US"
        private const val BUCKET_SECONDS = 14400L // 4h buckets
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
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

            val bucket = System.currentTimeMillis() / 1000 / BUCKET_SECONDS
            val wt = sha256Hex("$USER_AGENT::$WT_LANG::$token::$bucket::$WT_SALT")

            val res = app.get(
                "https://api.gofile.io/contents/$code?page=1&pageSize=100&sortField=name&sortDirection=1",
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "X-Website-Token" to wt,
                    "X-BL" to WT_LANG
                ),
                timeout = 60
            )
            val tree = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readTree(res.text)
            if (tree.get("status")?.asText() != "ok") return
            val children = tree.get("data")?.get("children") ?: return

            val cookie = mapOf("Cookie" to "accountToken=$token")
            if (children.isObject) {
                children.fields().forEach { (_, child) ->
                    val link = child.get("link")?.asText() ?: return@forEach
                    val name = child.get("name")?.asText().orEmpty()
                    if (link.startsWith("http")) {
                        HubCloud.emit("GoFile", name, link, null, HashSet(), callback, cookie, label = formatLabel(name))
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vidaraa  (vidaraa.cc/e/<code>, "2" watch button of episodes)
//
// POST /api/stream {"filecode": code, "device": "desktop", "codecs": [...]}
// answers {"streaming_url": <hls m3u8>, "subtitles": [{file_path, language}]}.
// ogbnequ.store is the mirror of the same platform and serves the same codes,
// so it is tried as the backup host when vidaraa.cc fails.
// ─────────────────────────────────────────────────────────────

open class Vidaraa : ExtractorApi() {
    override var name = "Vidaraa"
    override var mainUrl = "vidaraa.cc"
    override val requiresReferer = false

    companion object {
        private const val BACKUP_HOST = "ogbnequ.store"
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val code = Regex("""/e/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
                ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: return
            val origin = getBaseUrl(url)
            val hosts = listOfNotNull(
                origin.takeIf { it.startsWith("http") },
                "https://vidaraa.cc",
                "https://$BACKUP_HOST"
            ).distinct()

            for (host in hosts) {
                val res = runCatching {
                    app.post(
                        "$host/api/stream",
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "Referer" to "$host/e/$code"
                        ),
                        json = mapOf(
                            "filecode" to code,
                            "device" to "desktop",
                            "codecs" to listOf("avc1.42E01E", "mp4a.40.2")
                        ),
                        timeout = 30
                    )
                }.getOrNull() ?: continue
                val tree = runCatching {
                    com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readTree(res.text)
                }.getOrNull() ?: continue
                val stream = tree.get("streaming_url")?.asText() ?: continue
                if (!stream.startsWith("http")) continue

                val title = tree.get("title")?.asText().orEmpty()
                callback(
                    newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
                        this.quality = getIndexQuality(title)
                    }
                )
                // subtitle tracks
                tree.get("subtitles")?.takeIf { it.isArray }?.forEach { sub ->
                    val file = sub.get("file_path")?.asText() ?: return@forEach
                    val lang = sub.get("language")?.asText() ?: "Sub"
                    if (file.startsWith("http")) {
                        subtitleCallback(com.lagradost.cloudstream3.newSubtitleFile(lang, file))
                    }
                }
                return
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// HDPlay / PlayDrive  (hdplay4u.tv/watch/<imdbId> and playdrive.vip/e/...)
//
// The watch-online pages of the PA player family. The playable stream is
// sealed in window.__PA_PLAY__.k and unlocked by Seal (proof of work + XOR);
// the m3u8 needs the watch page as referer.
// ─────────────────────────────────────────────────────────────

open class HdPlay : ExtractorApi() {
    override var name = "HDPlay"
    override var mainUrl = "hdplay4u.tv"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val html = app.get(url, headers = HubResolver.ua).text
            val play = Seal.extractJson(html, "window.__PA_PLAY__") ?: return
            val sealed = Seal.parseK(play.get("k")) ?: return
            val nonce = Seal.findNonce(sealed.salt, sealed.check, sealed.maxNonce)
            val entries = Seal.decrypt(sealed, nonce) ?: return
            val streamUrl = Seal.pickStreamUrl(entries) ?: return

            callback(
                newExtractorLink(name, name, streamUrl, ExtractorLinkType.M3U8) {
                    this.referer = "${getBaseUrl(url)}/"
                    this.quality = Qualities.Unknown.value
                }
            )
            Seal.pickSubtitles(entries).forEach { (lang, file) ->
                subtitleCallback(com.lagradost.cloudstream3.newSubtitleFile(lang, file))
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

/** hdplay4u.net is the live domain now (hdplay4u.tv 301s to it); same PA player, same seal. */
open class HdPlayNet : HdPlay() {
    override var name = "HDPlay"
    override var mainUrl = "hdplay4u.net"
}

/** playdrive.vip pages use the same player and the same seal. */
open class PlayDrive : HdPlay() {
    override var name = "PlayDrive"
    override var mainUrl = "playdrive.vip"
}

// ─────────────────────────────────────────────────────────────
// StreamTape  (streamtape.cc/v/<id>/<file name>)
//
// The watch buttons of series pages (my-demon shape) decode (greenmotors)
// straight into streamtape /v/ links. The page hides the direct url behind
// a two-layer decoy scheme:
//   - the STATIC divs (ideoooolink / norobotlink / captchalink text
//     content) carry DECOY get_video urls with a wrong token: they answer
//     200 html, never a media redirect. The old code's first regex match
//     came from these divs and also swallowed the following markup (the
//     char class had no '<'), so no link was ever extracted.
//   - the REAL url is only assembled by the script into innerHTML:
//       document.getElementById('norobotlink').innerHTML =
//         '//streamtap' + ('xcde.cc/get_video?id=..&token=REAL')
//           .substring(1).substring(2);
//     = prefix + junk.drop(3). A second innerHTML family uses
//     .substring(4) (= junk.drop(4)). The ideoooolink variant usually
//     assembles a broken id (an extra char) - the verification below
//     filters such candidates out.
// get_video?..&dl=1 answers 302 with the tapecontent.net file - but only
// to GET: HEAD answers 200 html now, so the redirect is read from a GET
// without following it. The token is bound to the requesting ip, so the
// page and the get_video call must run on the device.
// Candidates are tried in order (script-built norobotlink first, then the
// other innerHTML assembles, then plain occurrences for old layouts /
// clones) and the first one that yields an http redirect is emitted.
// Quality comes from the file name in the /v/ url.
// ─────────────────────────────────────────────────────────────

open class StreamTape : ExtractorApi() {
    override var name = "StreamTape"
    override var mainUrl = "streamtape.cc"
    override val requiresReferer = false

    companion object {
        /**
         * innerHTML assemble with .substring(1).substring(2) (= drop 3 chars).
         * "get_video" must NOT be required inside the junk literal: the
         * obfuscation splits it anywhere - one request keeps the whole word
         * in the junk, the next only "get_v" in the prefix and "ideo?id=" in
         * the junk. The assembled link is filtered below instead.
         */
        private val SCRIPT_SUB12 = Regex(
            """document\.getElementById\('([^']+)'\)\.innerHTML\s*=\s*['"]([^'"]*)['"]\s*\+\s*(?:''\s*\+\s*)?\(\s*['"]([^'"]*)['"]\s*\)\.substring\(1\)\.substring\(2\)"""
        )

        /** innerHTML assemble with .substring(4) (= drop 4 chars) */
        private val SCRIPT_SUB4 = Regex(
            """document\.getElementById\('([^']+)'\)\.innerHTML\s*=\s*['"]([^'"]*)['"]\s*\+\s*(?:''\s*\+\s*)?\(\s*['"]([^'"]*)['"]\s*\)\.substring\(4\)"""
        )

        /**
         * Any plain get_video url (old layout / clones). '<' and whitespace
         * must stay excluded: the static div content runs straight into
         * "</div>" markup and the old char class ([^'"]+) swallowed it.
         */
        private val PLAIN_LINK = Regex("""get_video\?id=[^'"<>\s]+""")

        /** "/host/get_video?.." - the div content includes the host name itself */
        private val HOST_PATH = Regex("""^[^/\s"']+\.[a-zA-Z]{2,}/""")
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
            val fileName = url.substringAfterLast('/')

            // script-assembled candidates: (div id, assembled link)
            val script = mutableListOf<Pair<String, String>>()
            SCRIPT_SUB12.findAll(html).forEach { m ->
                val link = (m.groupValues[2] + m.groupValues[3].drop(3)).replace("\\/", "/")
                if (link.contains("get_video")) script.add(m.groupValues[1] to link)
            }
            SCRIPT_SUB4.findAll(html).forEach { m ->
                val link = (m.groupValues[2] + m.groupValues[3].drop(4)).replace("\\/", "/")
                if (link.contains("get_video")) script.add(m.groupValues[1] to link)
            }
            val plain = PLAIN_LINK.findAll(html)
                .map { it.value.replace("&amp;", "&") }
                .toList()

            /** '//host/x', '/host/x' and bare 'get_video?..' -> absolute url */
            fun absolutize(link: String): String = when {
                link.startsWith("http") -> link
                link.startsWith("//") -> "https:$link"
                link.startsWith("/") && HOST_PATH.containsMatchIn(link.drop(1)) ->
                    "https://" + link.drop(1) // "/streamtape.cc/..." includes the host
                else -> "${getBaseUrl(page.url)}/${link.removePrefix("/")}"
            }

            // norobotlink first (carries the real token on current pages),
            // then the other innerHTML assembles, then plain occurrences
            val ordered = script.sortedBy { it.first != "norobotlink" }.map { it.second } + plain
            for (link in ordered.distinct()) {
                val target = absolutize(link)
                val withDl = if (target.contains("?")) "$target&dl=1" else "$target?dl=1"
                // HEAD answers 200 html on streamtape now - only GET reveals
                // the 302 to the tapecontent.net file
                var final = runCatching {
                    val res = app.get(
                        withDl,
                        headers = HubResolver.ua,
                        referer = page.url,
                        allowRedirects = false
                    )
                    (res.headers["Location"] ?: res.headers["location"])
                        ?.takeIf { it.startsWith("http") }
                }.getOrNull() ?: continue
                // follow the remaining hops (media CDNs answer HEAD fine);
                // the get_video hop already ran above
                var hops = 0
                while (hops < 4) {
                    val next = runCatching {
                        val r = app.head(final, allowRedirects = false, timeout = 8000L, referer = page.url)
                        (r.headers["Location"] ?: r.headers["location"])?.takeIf { it.startsWith("http") }
                    }.getOrNull()
                    if (next == null) break
                    final = next
                    hops++
                }
                HubCloud.emit(name, fileName, final, page.url, HashSet(), callback)
                return
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// HDStream4u  (hdstream4u.com/file/<code> - the "WATCH" iframe of movies)
//
// VidHide-style player: the jwplayer setup (with the m3u8 urls in
// links.hls2 / links.hls4) is packed with the Dean Edwards base62 packer.
// hls4 is a relative /stream/... master.m3u8 on the same host and needs the
// file page as referer; hls2 is an absolute cdn url.
// ─────────────────────────────────────────────────────────────

open class HdStream4u : ExtractorApi() {
    override var name = "HDStream4u"
    override var mainUrl = "hdstream4u"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = HubResolver.ua)
            val html = page.text
            val unpacked = unpackJs(html) ?: return
            val hls4 = Regex(""""hls4"\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
            val hls2 = Regex(""""hls2"\s*:\s*"([^"]+)"""").find(unpacked)?.groupValues?.get(1)
            val stream = hls4?.takeIf { it.isNotBlank() }?.let {
                if (it.startsWith("http")) it else getBaseUrl(page.url) + it
            } ?: hls2?.takeIf { it.startsWith("http") } ?: return

            val title = page.document.title().orEmpty()
            callback(
                newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
                    this.referer = page.url
                    this.quality = getIndexQuality(title)
                }
            )
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

/**
 * Unpacks a Dean Edwards base62 packed script
 * (eval(function(p,a,c,k,e,d){...}('p',a,c,'k'.split('|'))); -> readable javascript).
 *
 * The packer lives in one <script> block and its eval call ends that block, so
 * the argument scan is anchored to the end of the block (\z). A plain
 * non-greedy match would stop at the first "))" inside the packed string and
 * cut the word list in half. The k argument can be a plain quoted string or a
 * 'w1|w2'.split('|') expression.
 */
internal fun unpackJs(source: String): String? {
    // the script block that holds the packer (eval is the whole block body)
    val script = Regex("""<script[^>]*>(.*?)</script>""", setOf(RegexOption.DOT_MATCHES_ALL))
        .findAll(source).mapNotNull { it.groupValues[1] }
        .firstOrNull { it.contains("eval(function(p,a,c,k,e,d)") }?.trim()
        ?: source.trim()

    val m = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\((.*?)\)\)\s*\z""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    ).find(script) ?: return null

    // split the four packer arguments at the top level, honoring quotes/escapes
    val raw = m.groupValues[1]
    val parts = mutableListOf<String>()
    val buf = StringBuilder()
    var inString = false
    var quote = ' '
    var escaped = false
    for (ch in raw) {
        if (inString) {
            buf.append(ch)
            if (escaped) escaped = false
            else if (ch == '\\') escaped = true
            else if (ch == quote) inString = false
        } else when (ch) {
            '\'', '"' -> {
                inString = true
                quote = ch
                buf.append(ch)
            }
            ',' -> {
                parts.add(buf.toString())
                buf.clear()
            }
            else -> buf.append(ch)
        }
    }
    parts.add(buf.toString())
    if (parts.size < 4) return null

    fun unquote(s: String): String {
        val t = s.trim()
        return when {
            t.length >= 2 && t.startsWith('\'') && t.endsWith('\'') -> t.substring(1, t.length - 1)
            t.length >= 2 && t.startsWith('"') && t.endsWith('"') -> t.substring(1, t.length - 1)
            else -> t
        }
    }

    val p = unquote(parts[0])
    val a = parts[1].trim().toIntOrNull() ?: return null
    val c = parts[2].trim().toIntOrNull() ?: return null
    // k: "'w1|w2'.split('|')" or a plain "'w1|w2'"
    val kSrc = parts[3].trim()
    val kWrapped = Regex("""^'([^']*)'\.split\('\|'\)$""").find(kSrc)
        ?: Regex("""^"([^"]*)"\.split\("\|"\)$""").find(kSrc)
    val k = (kWrapped?.groupValues?.get(1) ?: unquote(kSrc)).split("|")

    fun base62(n: Int): String {
        if (n == 0) return "0"
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        var v = n
        var out = ""
        while (v > 0) {
            out = digits[v % a] + out
            v /= a
        }
        return out
    }

    var out = p
    for (i in minOf(c, k.size) - 1 downTo 0) {
        val word = k.getOrNull(i).orEmpty()
        if (word.isBlank()) continue
        val token = Regex.escape(base62(i))
        out = Regex("""\b$token\b""").replace(out) { word }
    }
    return out
}

// ─────────────────────────────────────────────────────────────
// TurboVid  (hubstream.art/#<code> + watchhd.upns.live/#<code> + turboembed)
//
// The "PLAYER-2" watch links. Flow:
//   1. /api/public/resolve?file1=<code> (X-Forwarded-Host header) -> {url}
//      pointing at turboembed.com/<code>
//   2. turboembed /api/download/tiers?s=<code> -> quality tiers
//   3. POST /api/download/ticket {s, t} -> ticket + wait_ms (server enforced)
//   4. after the countdown POST /api/download/link {ticket} -> direct mp4
//      (video/mp4 with range support)
// ─────────────────────────────────────────────────────────────

open class TurboVid : ExtractorApi() {
    override var name = "TurboVid"
    override var mainUrl = "hubstream"
    override val requiresReferer = false

    private val mapper = jacksonObjectMapper()

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // 1) resolve the #hash code -> turboembed watch url
            val target: String = if (url.contains("turboembed", true)) {
                url.substringBefore("#")
            } else {
                val code = url.substringAfter("#", "").trim()
                if (code.isBlank()) return
                val base = getBaseUrl(url)
                val host = base.removePrefix("https://").removePrefix("http://")
                val res = app.get(
                    "$base/api/public/resolve",
                    params = mapOf("file1" to code, "host" to host),
                    headers = HubResolver.ua + mapOf("X-Forwarded-Host" to host),
                    timeout = 30
                )
                runCatching { mapper.readTree(res.text).get("url")?.asText() }
                    .getOrNull()?.takeIf { it.startsWith("http") } ?: return
            }

            // 2) turboembed tiers -> 3) ticket -> 4) link (per tier)
            val tBase = getBaseUrl(target)
            val fileCode = target.trimEnd('/').substringAfterLast('/')
            val tiersRes = app.get(
                "$tBase/api/download/tiers",
                params = mapOf("s" to fileCode),
                headers = HubResolver.ua,
                referer = target,
                timeout = 30
            )
            val tiers = runCatching {
                mapper.readTree(tiersRes.text).get("data")?.get("tiers")
            }.getOrNull() ?: return
            if (!tiers.isArray || tiers.size() == 0) return

            val seenUrls = HashSet<String>()
            for (tier in tiers) {
                val file = tier.get("file")?.asText() ?: continue
                runCatching { resolveTier(tBase, target, fileCode, file, seenUrls, callback) }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    private suspend fun resolveTier(
        tBase: String,
        pageUrl: String,
        fileCode: String,
        tierFile: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val ticketRes = app.post(
            "$tBase/api/download/ticket",
            headers = HubResolver.ua + mapOf("Referer" to pageUrl),
            json = mapOf("s" to fileCode, "t" to tierFile),
            timeout = 30
        )
        val data = runCatching { mapper.readTree(ticketRes.text).get("data") }.getOrNull() ?: return
        val ticket = data.get("ticket")?.asText() ?: return
        var waitMs = data.get("wait_ms")?.asLong(0L) ?: 0L

        // the countdown is enforced server side (425 too_early carries the
        // remaining time), so wait it out and retry a few times
        repeat(4) {
            kotlinx.coroutines.delay(kotlin.math.max(waitMs, 0L) + 400L)
            val linkRes = app.post(
                "$tBase/api/download/link",
                headers = HubResolver.ua + mapOf("Referer" to pageUrl),
                json = mapOf("ticket" to ticket),
                timeout = 30
            )
            val tree = runCatching { mapper.readTree(linkRes.text) }.getOrNull() ?: return
            val link = tree.get("data")?.get("url")?.asText()
            if (link != null && link.startsWith("http")) {
                HubCloud.emit(name, tierFile, link, pageUrl, seenUrls, callback)
                return
            }
            // too_early -> the error body carries the remaining wait
            waitMs = tree.get("error")?.get("wait_ms")?.asLong(0L) ?: 0L
            if (waitMs <= 0L) return
        }
    }
}

/** watchhd.upns.live pages use the same resolve api and the same chain. */
open class WatchHd : TurboVid() {
    override var name = "WatchHD"
    override var mainUrl = "watchhd.upns.live"
}

/** backup: direct turboembed.com watch urls (same chain, no #hash step). */
open class TurboEmbed : TurboVid() {
    override var name = "TurboVid"
    override var mainUrl = "turboembed"
}

/** play4u.org watch pages (same PA player family as hdplay4u.tv / playdrive.vip). */
open class Play4u : HdPlay() {
    override var name = "Play4u"
    override var mainUrl = "play4u.org"
}
