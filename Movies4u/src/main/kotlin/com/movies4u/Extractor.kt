package com.movies4u

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.USER_AGENT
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.getQualityFromName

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
 * "Ramayana.2026.480p.WEB-DL.Hindi.ESub.x264" -> "WEB-DL".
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

/** the browser user agent the site's own pages send */
internal val SITE_UA = mapOf(
    "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
)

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
        throw IllegalStateException("Movies4u: seal nonce not found")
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

    /**
     * Mirror hosts of the /range/ CDN from the decrypted `p.rv` patch entry
     * (player.js rotates the host part of the stream url through them).
     */
    fun pickMirrorHosts(entries: JsonNode?): List<String> {
        if (entries == null || !entries.isArray) return emptyList()
        for (entry in entries) {
            if (!entry.isArray || entry.size() < 2) continue
            val path = entry.get(0)
            if (path?.takeIf { it.isArray && path.size() > 0 }?.get(path.size() - 1)?.asText() != "rv") continue
            val node = entry.get(1) ?: continue
            val hosts = mutableListOf<String>()
            if (node.isArray) {
                node.forEach { h -> h.takeIf { it.isTextual }?.asText()?.let { hosts.add(it) } }
            }
            return hosts.filter { it.startsWith("http") }
        }
        return emptyList()
    }
}

// ─────────────────────────────────────────────────────────────
// Shared emit: one process-wide url set. The same file can be
// reached through several dispatch paths at once (a HubCloud
// drive opened directly AND through the m4ulinks list), and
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

// ─────────────────────────────────────────────────────────────
// PlayDrive  (playdrive.vip/e/<code> - the watch-online iframe
// of every Movies4u post; /e/<code>/s-XX/ep-YY picks a series
// episode)
//
// The playable stream is sealed in window.__PA_PLAY__.k and
// unlocked by Seal (proof of work + XOR). The decrypted patch
// also carries `rv` - mirror hosts for the /range/ CDN path
// (player.js rotates the host on failures). The primary url and
// every mirror are emitted so the app can try each when one
// host is blocked for the user's network.
// ─────────────────────────────────────────────────────────────

open class PlayDrive : ExtractorApi() {
    override var name = "PlayDrive"
    override var mainUrl = "playdrive.vip"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val html = app.get(url, headers = SITE_UA).text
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
            // range-CDN mirrors: same path on the rv hosts (player.js just
            // swaps the host part); emitted as extra sources
            Seal.pickMirrorHosts(entries).forEach { host ->
                val mirror = swapHost(streamUrl, host) ?: return@forEach
                if (mirror == streamUrl) return@forEach
                callback(
                    newExtractorLink(name, "$name Mirror", mirror, ExtractorLinkType.M3U8) {
                        this.referer = "${getBaseUrl(url)}/"
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
            Seal.pickSubtitles(entries).forEach { (lang, file) ->
                subtitleCallback(com.lagradost.cloudstream3.newSubtitleFile(lang, file))
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /** replace the host of a url, keeping scheme, path and query */
    private fun swapHost(url: String, newHost: String): String? = try {
        val host = newHost.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val uri = java.net.URI(url)
        "${uri.scheme}://$host${uri.rawPath}" +
            (uri.rawQuery?.let { "?$it" } ?: "")
    } catch (_: Exception) {
        null
    }
}

/** play4u.org watch pages (same PA player family as playdrive.vip). */
open class Play4u : PlayDrive() {
    override var name = "Play4u"
    override var mainUrl = "play4u.org"
}

// ─────────────────────────────────────────────────────────────
// HubCloud  (hubcloud.mov /drive/<id> and /box/<id>)
//
// /drive/<id>: page -> "Generate Direct Download Link" (a#download or
//   var url) -> gamerxyt.com/hubcloud.php server buttons. Kept servers:
//   T3 (t3dl.php 302 -> signed R2 mkv), FSL / FSLv2 (signed R2, plays with
//   no headers), Buzz (fuckingfast.net htmx), MGT (transfer.it -> MEGA),
//   Pixel (pixeldrain, live id from JS), Watch Online (play4u b64 wrapper,
//   usually the same FSL url -> deduped), direct GDrive links.
//   Dropped: Telegram, TBOX (deflate .zip wrap), the dead pixeldrain
//   look-alike proxy on hubcloud itself.
// /box/<id>: the page holds a "Generate Direct Download Link" anchor
//   (?t=token); the generated page carries the buttons (FSLv2,
//   PixelServer, Buzz, MGT, Gofile -> GoFile extractor).
// ─────────────────────────────────────────────────────────────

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
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            if (url.contains("/box/", ignoreCase = true)) {
                boxPage(url, callback)
            } else {
                drivePage(url, callback)
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /** hubcloud /box/<id>: the buttons live behind the ?t= generate anchor. */
    private suspend fun boxPage(url: String, callback: (ExtractorLink) -> Unit) {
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
            pageButtons(generated.document, seenUrls, callback)
        }
        // older boxes can carry the buttons directly
        pageButtons(page.document, seenUrls, callback)
    }

    /** hubcloud /drive/<id>: page -> gamerxyt hubcloud.php -> server buttons. */
    private suspend fun drivePage(url: String, callback: (ExtractorLink) -> Unit) {
        val drivePage = app.get(url, headers = SITE_UA)
        val doc = drivePage.document
        val gamer = doc.selectFirst("a#download")?.attr("href")?.takeIf { it.startsWith("http") }
            ?: Regex("""var url\s*=\s*['"]([^'"]+)['"]""").find(doc.toString())?.groupValues?.get(1)
            // vcloud.my (the old hubcloud front): var url = atob(atob('...'))
            ?: extractDoubleAtob(doc.toString())
            ?: return
        val gamerPage = app.get(gamer, headers = SITE_UA, referer = drivePage.url)
        pageButtons(gamerPage.document, HashSet(), callback)
    }

    /** `var url = atob(atob('...'))` - the double-base64 link form of vcloud.my pages */
    private fun extractDoubleAtob(html: String): String? {
        val b64 = Regex("""var\s+url\s*=\s*atob\s*\(\s*atob\s*\(\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1) ?: return null
        return runCatching {
            val first = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            String(Base64.decode(first, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    /**
     * The shared server-button loop (works for the gamerxyt page and the
     * box page - same button markup, same server families).
     */
    private suspend fun pageButtons(
        doc: org.jsoup.nodes.Document,
        seenUrls: MutableSet<String>,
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
                    // the Gofile button (box pages): hand it to the GoFile extractor
                    href.contains("gofile", true) ->
                        loadExtractor(href, pageUrlOf(doc), gofileSubs, callback)

                    // T3 = fast server: t3dl.php 302s to a signed R2 mkv
                    text.contains("T3", true) || href.contains("t3dl.php", true) ->
                        t3(href, seenUrls, callback)

                    // Server : 10Gbps -> gpdl/google redirect chain -> direct url
                    text.contains("10Gbps", true) || href.contains("gpdl", true) ->
                        tenGbps(href, seenUrls, callback)

                    // direct Google Drive / googleusercontent links
                    href.contains("drive.google", true) || href.contains("googleusercontent", true) ->
                        gdrive(href, seenUrls, callback)

                    text.contains("FSLv2", true) -> Emit.link("FSLv2", fileNameOf(doc), href, null, seenUrls, callback, label = formatLabel(fileNameOf(doc)))
                    text.contains("FSL", true) -> Emit.link("FSL", fileNameOf(doc), href, null, seenUrls, callback, label = formatLabel(fileNameOf(doc)))
                    text.contains("Buzz", true) -> buzz(href, seenUrls, callback)
                    text.contains("MGT", true) || href.contains("transfer.it", true) ->
                        mgt(href, seenUrls, callback)
                    // Pixel before "Download File": the button can be a pixeldrain link too
                    text.contains("Pixel", true) || href.contains("pixeldrain", true) ->
                        pixel(href, seenUrls, callback)
                    // Older uploads: "Download File [1.07 GB]" = direct workers.dev mkv
                    text.contains("Download File", true) -> Emit.link("HubCloud", fileNameOf(doc), href, null, seenUrls, callback, label = formatLabel(fileNameOf(doc)))
                    text.startsWith("Watch", true) -> watch(href, seenUrls, callback)
                }
            }
        }
    }

    private fun pageUrlOf(doc: org.jsoup.nodes.Document): String =
        doc.location().ifBlank { "https://hubcloud.mov/" }

    private fun fileNameOf(doc: org.jsoup.nodes.Document): String =
        doc.title() ?: ""

    /** the box pages only hand gofile links over; their subtitles flow through GoFile */
    private val gofileSubs: (com.lagradost.cloudstream3.SubtitleFile) -> Unit = {}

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

    /** Watch Online = hubcloud play4u page ?u=b64(url). googleusercontent decodes die with 403. */
    private suspend fun watch(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val u = Regex("[?&]u=([^&]+)").find(href)?.groupValues?.get(1) ?: return
        val real = runCatching { b64d(URLDecoder.decode(u, "UTF-8")) }.getOrNull() ?: return
        if (!real.startsWith("http") || real.contains("googleusercontent")) return
        // the play4u wrapper plays this url directly. It is usually the SAME
        // signed R2 link as the FSL download button, which is emitted first -
        // so the normal seenUrls dedupe would swallow the Watch source
        // entirely and the user would see no watch-online entry. Emit around
        // the local set (the process-wide Emit.seen still applies).
        if (!Emit.seen(real)) {
            Emit.link("Watch", "", real, null, HashSet(), callback)
        }
    }

    /** T3: hubcloud /drive/t3dl.php?id= answers 302 with a signed R2 url. */
    private suspend fun t3(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val direct = resolveFinalUrl(href) ?: return
        // resolveFinalUrl returns the input when there was no Location - that
        // means the server answered an error page, nothing to play
        if (direct == href || !direct.startsWith("http")) return
        Emit.link("T3", "", direct, null, seenUrls, callback)
    }

    /**
     * Server : 10Gbps: follow the redirect chain and keep the final direct url.
     * Some chains land on a wrapper page whose url keeps the target in link=.
     */
    private suspend fun tenGbps(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        var redirect = resolveFinalUrl(href) ?: href
        if (redirect.contains("link=")) {
            val raw = redirect.substringAfter("link=")
            redirect = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        if (!redirect.startsWith("http")) return
        Emit.link("10Gbps", "", redirect, null, seenUrls, callback)
    }

    /** Direct Google links: drive.google.com file links -> usercontent download endpoint. */
    private suspend fun gdrive(href: String, seenUrls: MutableSet<String>, callback: (ExtractorLink) -> Unit) {
        val url = if (href.contains("drive.google", true)) {
            val id = Regex("/file/d/([A-Za-z0-9_-]+)").find(href)?.groupValues?.get(1)
                ?: Regex("[?&]id=([A-Za-z0-9_-]+)").find(href)?.groupValues?.get(1)
            if (id != null) "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t" else href
        } else {
            href
        }
        Emit.link("GDrive", "", url, null, seenUrls, callback)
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

    // ───────────────────────── MGT  (transfer.it/t/<id> - MEGA backed) ─────────────────────────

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

/** vcloud.my - the old hubcloud front used by the site's earlier posts. */
class VCloud : HubCloud() {
    override var name = "V-Cloud"
    override var mainUrl = "vcloud"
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
            val tree = jacksonObjectMapper().readTree(res.text)
            if (tree.get("status")?.asText() != "ok") return
            val children = tree.get("data")?.get("children") ?: return

            val cookie = mapOf("Cookie" to "accountToken=$token")
            if (children.isObject) {
                children.fields().forEach { (_, child) ->
                    val link = child.get("link")?.asText() ?: return@forEach
                    val name = child.get("name")?.asText().orEmpty()
                    if (link.startsWith("http")) {
                        Emit.link("GoFile", name, link, null, HashSet(), callback, cookie, label = formatLabel(name))
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// gdlink.dev serves the GDFlix page engine (same "FAST CLOUD / QUICK DL" +
// DRIVEBOT buttons, same footer); it only fronts a different domain
class GdLink : GdflixBase() {
    override var name = "GdLink"
    override var mainUrl = "gdlink"
}

// ─────────────────────────────────────────────────────────────
// DriveBot  (drivebot.sbs/download?id=<b64>&do=<b64> - the
// "DRIVEBOT [50MB/S]" button of GDFlix pages)
//
// The query ids are base64 of the GDFlix file reference; the page
// is a Google Drive backed mirror. Host currently answers SERVFAIL
// in DNS (lame delegation) - kept for when the domain returns.
// ─────────────────────────────────────────────────────────────

open class DriveBot : ExtractorApi() {
    override var name = "DriveBot"
    override var mainUrl = "drivebot"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = SITE_UA, referer = referer, timeout = 30)
            val html = page.text
            // direct download links the page can carry
            val seen = HashSet<String>()
            for (pattern in listOf(
                Regex("""https://[a-z0-9-]+\.r2\.cloudflarestorage\.com/[^"'\s<>]+"""),
                Regex("""https://drive\.usercontent\.google\.com/[^"'\s<>]+"""),
                Regex("""https://[a-z0-9.-]+\.workers\.dev/[^"'\s<>]+""")
            )) {
                pattern.findAll(html).map { it.value }.forEach { link ->
                    Emit.link(name, "", link, page.url, seen, callback)
                }
            }
            // anchor buttons that trigger the drive download
            for (anchor in page.document.select("a[href]")) {
                val text = anchor.text().trim().lowercase()
                val link = anchor.attr("abs:href").ifBlank { anchor.attr("href") }
                if (!link.startsWith("http")) continue
                if (text.contains("download") || text.contains("get link")) {
                    runCatching {
                        val direct = resolveFinalUrl(link, page.url) ?: return@runCatching
                        if (direct != link) Emit.link(name, "", direct, page.url, seen, callback)
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted (dead domain included)
        }
    }
}

class DriveBotHandle : DriveBot()

// ─────────────────────────────────────────────────────────────
// HubDrive  (hubdrive.blog/file/<id> - a download button host on
// the m4ulinks pages)
//
// POST /ajax.php?ajax=direct-download {id} answers a /dl/ landing
// page; its "Download Here" / "Try Instant" buttons (workers.dev
// GDrive mirrors, r2.dev, data.gd) are the playable files. When
// the instant download cannot be generated, the HubCloud drive/box
// the page links still carries the file, so it is dispatched to
// the HubCloud extractor as a fallback.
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
            val page = app.get(url, headers = SITE_UA)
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
                    loadExtractor(inner, url, subtitleCallback, callback)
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
            headers = SITE_UA + mapOf(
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
                    headers = SITE_UA,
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
                    Emit.link(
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
            Emit.link("HubDrive", fn, gd, null, seenUrls, callback, label = formatLabel(fn))
        }
        return seenUrls.isNotEmpty()
    }
}

// ─────────────────────────────────────────────────────────────
// Fastxyz  (fastxyz.in/file.php?id=<b64>)
//
// "A Simple Drive Downloading Site" fronting MediaFire: the page
// carries a tokenized link (wwa.fastxyz.in/files/downloadmf/
// file_id_token.php?fid=<same b64>) whose answer is a MediaFire
// page; its first download###.mediafire.com href is the file.
// ─────────────────────────────────────────────────────────────
open class Fastxyz : ExtractorApi() {
    override var name = "Fastxyz"
    override var mainUrl = "fastxyz"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = getBaseUrl(url)
            val page = app.get(url, headers = SITE_UA, referer = referer, timeout = 30)
            // tokenized MediaFire hop on the mirror subdomain
            val token = Regex("""href="([^"]*file_id_token\.php\?fid=[^"]+)"""")
                .find(page.text)?.groupValues?.get(1) ?: return
            val tokenUrl = if (token.startsWith("http")) token else "$base/${token.trimStart('/')}"
            val mf = app.get(tokenUrl, headers = SITE_UA, referer = page.url, timeout = 60)
            // MediaFire page -> first direct download host href
            val direct = Regex("""href="(https?://download[\w.-]+/[^"]+)"""")
                .find(mf.text)?.groupValues?.get(1) ?: return
            val fileName = Regex("""<title>([^<]*)</title>""", RegexOption.IGNORE_CASE)
                .find(mf.text)?.groupValues?.get(1)?.trim().orEmpty()
            Emit.link(name, fileName, direct, mf.url, HashSet(), callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// M4uPlay  (m4uplay.quest/file/<code> - the "Watch Online"
// button host of Movies4u posts; same VidHide-family player
// as morencius.com embeds)
//
// The page bootstraps jwplayer through Dean Edwards' eval
// packer. Unpacked, the config holds a `links` object with
// hls2 (dramiyos-cdn master.m3u8 + token query) and hls3
// (cloudvexario master.txt) sources - tried in the site's own
// priority order hls4 > hls3 > hls2 - plus a captions track
// (acek-cdn <code>_eng.vtt); the /dl?op=get_slides storyboard
// and the logo are skipped (kind != captions).
// ─────────────────────────────────────────────────────────────

open class M4uPlay : ExtractorApi() {
    override var name = "M4uPlay"
    override var mainUrl = "m4uplay"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val page = app.get(url, headers = SITE_UA, referer = referer, timeout = 30)
            val config = unpackEval(page.text) ?: return

            // video: the site's own priority order hls4 > hls3 > hls2
            val link = Regex("""["']hls4["']\s*:\s*["']([^"']+)["']""").find(config)?.groupValues?.get(1)
                ?: Regex("""["']hls3["']\s*:\s*["']([^"']+)["']""").find(config)?.groupValues?.get(1)
                ?: Regex("""["']hls2["']\s*:\s*["']([^"']+)["']""").find(config)?.groupValues?.get(1)
                ?: return
            callback.invoke(
                newExtractorLink(name, name, link, ExtractorLinkType.M3U8) {
                    this.referer = "${getBaseUrl(url)}/"
                    this.quality = Qualities.Unknown.value
                }
            )

            // subtitles: caption tracks of the jwplayer config (kind:"captions");
            // the get_slides storyboard and the logo do not carry that kind
            Regex("""\{file:"([^"]+)",label:"([^"]*)",kind:"captions"\}""")
                .findAll(config).forEach { m ->
                    val file = m.groupValues[1]
                    val label = m.groupValues[2].ifBlank { "English" }
                    if (file.startsWith("http")) {
                        runCatching {
                            subtitleCallback(com.lagradost.cloudstream3.newSubtitleFile(label, file))
                        }
                    }
                }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /**
     * Dean Edwards' packer: eval(function(p,a,c,k,e,d){...}('payload',a,c,'k1|k2...'.split('|')))
     * Returns the unpacked javascript, or null when the page has no packed
     * script and no plain jwplayer setup.
     */
    private fun unpackEval(html: String): String? {
        // packed form
        Regex(
            """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)\)\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.let { m ->
            val payload = m.groupValues[1].replace("\\'", "'")
            val radix = m.groupValues[2].toIntOrNull() ?: return null
            val dict = m.groupValues[4].split('|')
            fun token(n: Int): String {
                var v = n
                val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
                var s = ""
                while (v > 0) { s = chars[v % radix] + s; v /= radix }
                return s.ifEmpty { "0" }
            }
            var out = payload
            for (i in dict.indices) {
                if (dict[i].isNotEmpty()) {
                    out = Regex("""\b${Regex.escape(token(i))}\b""").replace(out, dict[i])
                }
            }
            return out
        }
        // plain form
        return html.takeIf { it.contains("jwplayer(") && it.contains("setup(") }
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
