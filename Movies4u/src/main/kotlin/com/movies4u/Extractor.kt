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

// ─────────────────────────────────────────────────────────────
// GDFlix  (gdflix.vip/file/<id> -> newN.gdflix.io, Google Drive
// files sharing platform)
//
// Buttons on the file page:
//   Login To DL [10GBPS]  -> account gated, skipped
//   FAST CLOUD / QUICK DL -> /cflare/<ts>/<id> two-stage flow:
//     1. POST the page (FormData action=cloud, key, action_token,
//        header x-token: <hostname>) -> {"url": "/cloud/<ts2>/<id>?token=.."}
//     2. GET that url (session cookie) -> task page (task-data JSON)
//     3. poll the same url with &xhr=1 -> {"done":true,"redirect":"..."}
//     4. the redirect page repeats the POST with action=quick and its own
//        key -> poll -> the final url redirects to the direct download
//        (the site can keep the task "In Queue" for a long time; the
//        polling budget is capped so a busy server does not hang the app)
//   DRIVEBOT [50MB/S]     -> drivebot.sbs/download?id=<b64>&do=<b64>
//                            (handed to the DriveBot extractor)
//   Cloud Resume Download -> cloud-dl.*.workers.dev/<hash> (answers a
//                            "File ID Empty" status json - dead route, skipped)
// Link name format: "Gdflix [source]"
// ─────────────────────────────────────────────────────────────

open class GdflixBase : ExtractorApi() {
    override var name = "Gdflix"
    override var mainUrl = "gdflix"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val res = app.get(url, headers = SITE_UA)
            val doc = res.document
            val base = getBaseUrl(res.url)
            val fileName = doc.title().substringAfter("|").trim().ifBlank { doc.title() }

            for (anchor in doc.select("a[href]")) {
                val text = anchor.text().trim()
                val link = anchor.attr("href").trim()
                if (link.isBlank() || text.isBlank()) continue
                val abs = if (link.startsWith("http")) link else "$base$link"

                when {
                    // account gated
                    text.contains("10GBPS", true) -> {}

                    // the two-stage cloud flow (cflare and cloud share it)
                    text.contains("FAST CLOUD", true) || text.contains("QUICK DL", true) ||
                        abs.contains("/cflare/", true) || abs.contains("/cloud/", true) ->
                        runCatching { cloudFlow(abs, fileName, callback) }

                    // drivebot mirror (b64 file reference)
                    text.contains("DRIVEBOT", true) || link.contains("drivebot", true) ->
                        runCatching { loadExtractor(abs, url, subtitleCallback, callback) }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /**
     * POST step of the cloud flow. Returns the relative url the server
     * answered, or null. The key is page specific and read from the page's
     * own generate() script.
     */
    private suspend fun postAction(pageUrl: String, action: String): String? {
        val page = app.get(pageUrl, headers = SITE_UA)
        val key = Regex("""formData\.append\("key",\s*"([^"]+)"\);""")
            .find(page.text)?.groupValues?.get(1) ?: return null
        val res = app.post(
            pageUrl,
            headers = SITE_UA + mapOf("x-token" to getBaseUrl(pageUrl).removePrefix("https://").removePrefix("http://")),
            data = mapOf("action" to action, "key" to key, "action_token" to "")
        )
        val tree = runCatching { jacksonObjectMapper().readTree(res.text) }.getOrNull() ?: return null
        if (tree.get("error")?.asBoolean(false) == true) return null
        return tree.get("url")?.asText()?.takeIf { it.isNotBlank() }
    }

    /** poll the task url (xhr) until done or the budget runs out. */
    private suspend fun pollTask(taskUrl: String): String? {
        repeat(8) {
            val body = runCatching {
                app.get(
                    "$taskUrl${if (taskUrl.contains("?")) "&" else "?"}xhr=1",
                    headers = SITE_UA + mapOf("X-Requested-With" to "XMLHttpRequest")
                ).text
            }.getOrNull() ?: return null
            val tree = runCatching { jacksonObjectMapper().readTree(body) }.getOrNull() ?: return null
            val redirect = tree.get("redirect")?.asText()
            if (tree.get("done")?.asBoolean(false) == true && !redirect.isNullOrBlank()) {
                return redirect
            }
            kotlinx.coroutines.delay(4000L)
        }
        return null
    }

    private suspend fun cloudFlow(startUrl: String, fileName: String, callback: (ExtractorLink) -> Unit) {
        val base = getBaseUrl(startUrl)
        // stage 1: action=cloud -> task url
        val taskRel = postAction(startUrl, "cloud") ?: return
        val taskUrl = base + taskRel
        // stage 2: poll the task
        val nextRel = pollTask(taskUrl) ?: return
        val nextUrl = base + nextRel
        // stage 3: the next page repeats the flow with action=quick
        val quickRel = postAction(nextUrl, "quick") ?: run {
            // some files skip the quick step and redirect straight to the file
            Emit.link("Gdflix", fileName, nextUrl, base, HashSet(), callback, label = formatLabel(fileName))
            return
        }
        val quickUrl = base + quickRel
        val finalRel = pollTask(quickUrl) ?: return
        val finalUrl = base + finalRel
        // the final url 302s to the direct download - keep the landing url,
        // ExoPlayer follows redirects itself
        Emit.link("Gdflix", fileName, finalUrl, base, HashSet(), callback, label = formatLabel(fileName))
    }
}

class Gdflix : GdflixBase()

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
// the m4ulinks pages, ported from the HDHub4u extension)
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
// Filepress / FileBee  (filebee.xyz -top -live, filepress.*)
//
// The biggest m4ulinks button family (~31k buttons) runs the
// Filepress SPA platform, ported from the MovieDokan extension.
// Every action is a JSON API gated by the server; Cloudflare
// guards the domain, so the first page request runs through
// CloudflareKiller (the clearance cookies stay in the shared
// cookie jar for the follow-up api calls).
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

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val fileId = FILE_ID_REGEX.find(url)?.groupValues?.get(1) ?: return
            var base = getBaseUrl(url)

            // first contact must clear Cloudflare; the cookie jar keeps the
            // clearance for the follow-up api calls
            val cf = CloudflareKiller()
            runCatching {
                val res = app.get(url, referer = referer, interceptor = cf, timeout = 60)
                res.url.takeIf { it.startsWith("http") }?.let { base = getBaseUrl(it) }
            }.getOrNull() ?: runCatching {
                app.get(url, referer = referer, timeout = 60)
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

            // 1) watch online - strictly server-gated: sources only exist when
            //    the server prepared the watch stream, otherwise nothing is emitted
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

            // 2) fast download (gpixelFastDownload) - two-stage job with
            //    polling: stage 1 POST /api/file/downlaod/ -> 24 hex job id
            //    (or a running job); stage 2 POST /api/file/downlaod2/ -> the
            //    direct link once the server-side copy finished. A single
            //    immediate call usually lands mid-job, hence the retry loops.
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
                    // data can also be a pending object ({"status":"pending",
                    // "progress":0}); keep polling, the server-side copy
                    // usually finishes within a few tries
                    delay(4000)
                }

                // only abandon the fast-download block here - a bare return
                // would skip the dotFlix / telegram methods below, the only
                // ones that work for many files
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

    /**
     * One watch source. FASTCDN / RCLOUD entries with a file code stream
     * through the telegram-backed CDN; every other type goes through the
     * per-index API.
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
     * dotFlixDownlaod returns https://new3.dotflix.shop/share/<code>. The
     * share page needs a Cloudflare Turnstile verification before POST
     * /api/extract-download returns the real downloadUrl, so the page is run
     * in a WebView and its session cookie is reused for the API call.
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
// plugin registers - loadExtractor routes every domain of the family here
// (startsWith on bare domains, fuzzy>80 on subdomain mirrors).
open class FileBeeBase : FilepressBase() {
    override var name = "FileBee"
    override var mainUrl = "filebee"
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
