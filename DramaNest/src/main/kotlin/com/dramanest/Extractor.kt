package com.dramanest

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ─────────────────────────────────────────────────────────────
// Shared helpers
// ─────────────────────────────────────────────────────────────

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** scheme + host of a url, or null when unparseable */
private fun urlOrigin(url: String): String? = try {
    val u = URI(url)
    if (u.scheme == null || u.host == null) null else "${u.scheme}://${u.host}"
} catch (_: Exception) {
    null
}

/**
 * Process-wide url dedupe. The same platform link can be reached through
 * several of the players at once (they share upstream CDNs), so per-call
 * sets are not enough.
 */
private object LinkDedupe {
    private val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

    fun isNew(url: String): Boolean = seenUrls.add(url)
}

/**
 * Verified emit: a link only reaches the app when it is a real http(s)
 * address, has not been emitted for this call and has not been emitted
 * anywhere else in this process.
 */
private suspend fun emitLink(
    source: String,
    label: String,
    url: String,
    type: ExtractorLinkType,
    quality: Int? = null,
    referer: String? = null,
    headers: Map<String, String> = emptyMap(),
    localSeen: MutableSet<String>,
    callback: (ExtractorLink) -> Unit
) {
    if (!url.startsWith("http")) return
    if (!localSeen.add(url)) return
    if (!LinkDedupe.isNew(url)) return
    callback(
        newExtractorLink(source, label, url, type) {
            this.quality = quality ?: Qualities.Unknown.value
            if (referer != null) this.referer = referer
            if (headers.isNotEmpty()) this.headers = headers
        }
    )
}

/** Verified subtitle emit: http(s) urls only, once per call. */
private suspend fun pushSub(
    label: String?,
    url: String?,
    headers: Map<String, String> = emptyMap(),
    seen: MutableSet<String>,
    subtitleCallback: (SubtitleFile) -> Unit
) {
    if (url.isNullOrBlank() || !url.startsWith("http")) return
    if (!seen.add(url)) return
    runCatching {
        subtitleCallback(
            newSubtitleFile(label?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtitles", url) {
                if (headers.isNotEmpty()) this.headers = headers
            }
        )
    }
}

/** numeric pixel height out of a label like "1080p" / "1600p" */
private fun heightOf(label: String?): Int? {
    val raw = label ?: return null
    Regex("""(\d{3,4})[pP]?""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?.let { if (it in 100..4320) return it }
    return when {
        raw.contains("4k", true) || raw.contains("2160", true) -> 2160
        else -> null
    }
}

/** url-safe base64 without padding */
private fun b64UrlEncode(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

/** url-safe base64 decode with padding repair */
private fun b64UrlDecode(text: String): ByteArray? = runCatching {
    val clean = text.trim().trimEnd('=')
    Base64.decode(clean, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}.getOrNull()

private fun hexDecode(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    return try {
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
    } catch (_: Exception) {
        null
    }
}

private fun hexEncode(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }

private fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

private fun hmacSha256(key: ByteArray, message: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(message.toByteArray(Charsets.UTF_8))
}

private fun randomHex(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    SecureRandom().nextBytes(bytes)
    return hexEncode(bytes)
}

// ─────────────────────────────────────────────────────────────
// VidZee  (player.vidzee.wtf/embed/{movie|tv}/{tmdb}[/s/e]?sr={n})
//
// The player resolves everything through core.vidzee.wtf:
//   GET /streams/{movie|tv}/{tmdb}[/s/e]?s={server}&e={ep}
//     -> {"c": "<base64 sealed blob>"}
//   GET /subs/{movie|tv}/{tmdb}[/s/e]
//     -> [{"label": "English", "file": "https://..vtt"}]
//
// The seal is RC4 with a 32-byte key extracted from the player's wasm
// module (identity sbox -> key schedule -> 2048 keystream warm-up steps
// -> one PRGA byte per data byte). Server names: "dcloud" answers with
// the original audio track; language servers are named "v{1..8}:{Language}"
// and the version prefix differs per title, so every prefix is probed.
// The decrypted payload carries the playback url plus the Referer header
// its CDN requires.
// ─────────────────────────────────────────────────────────────

class VidZee : ExtractorApi() {
    override var name = "VidZee"
    override var mainUrl = "https://player.vidzee.wtf"
    override val requiresReferer = false

    companion object {
        private const val CORE = "https://core.vidzee.wtf"

        /** the wasm stream seal: static RC4 key + 2048-step warm-up */
        private val SEAL_KEY = byteArrayOf(
            0xe4.toByte(), 0xf9.toByte(), 0xb2.toByte(), 0x7d.toByte(),
            0x8c.toByte(), 0x1a.toByte(), 0x6e.toByte(), 0xf5.toByte(),
            0x03.toByte(), 0x7d.toByte(), 0xb9.toByte(), 0x8a.toByte(),
            0xc5.toByte(), 0x4e.toByte(), 0x21.toByte(), 0xf0.toByte(),
            0xb9.toByte(), 0xd6.toByte(), 0xc3.toByte(), 0xa7.toByte(),
            0x81.toByte(), 0xfe.toByte(), 0x42.toByte(), 0xad.toByte(),
            0x65.toByte(), 0xc0.toByte(), 0xe9.toByte(), 0xb7.toByte(),
            0x3f.toByte(), 0x14.toByte(), 0x8a.toByte(), 0x2d.toByte()
        )

        /** sr embed parameter -> language the player picks */
        private val SR_LANGUAGES = mapOf(
            "3" to "English", "5" to "English", "7" to "Hindi", "8" to "Bengali",
            "9" to "Tamil", "10" to "Telugu", "11" to "Malayalam"
        )

        private const val WARMUP_STEPS = 2048
    }

    /** the player's stream seal: RC4 (embedded key) + keystream warm-up */
    private fun sealDecrypt(data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (k in 0 until 256) {
            j = (j + s[k] + (SEAL_KEY[k % SEAL_KEY.size].toInt() and 0xFF)) and 0xFF
            val t = s[k]; s[k] = s[j]; s[j] = t
        }
        var i = 0
        repeat(WARMUP_STEPS) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
            out[k] = (data[k].toInt() xor s[(s[i] + s[j]) and 0xFF]).toByte()
        }
        return out
    }

    /** {"c": sealed} -> decrypted stream payload, or null */
    private fun parseSealed(body: String): JSONObject? {
        val c = runCatching { JSONObject(body) }.getOrNull()
            ?.optString("c")?.takeIf { it.isNotBlank() } ?: return null
        val blob = b64UrlDecode(c) ?: Base64.decode(c, Base64.NO_WRAP).let { runCatching { it }.getOrNull() }
            ?: return null
        val plain = String(sealDecrypt(blob), Charsets.UTF_8)
        val start = plain.indexOf('{')
        val end = plain.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(plain.substring(start, end + 1)) }.getOrNull()
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // path: /embed/{movie|tv}/{tmdb}[/{season}/{episode}]
            val m = Regex("""/embed/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
                .find(url.substringBefore("?")) ?: return
            val type = m.groupValues[1]
            val tmdb = m.groupValues[2]
            val season = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }
            val episode = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }

            val sr = Regex("[?&]sr=(\\d+)").find(url)?.groupValues?.get(1) ?: "3"
            val language = SR_LANGUAGES[sr] ?: "English"

            // api paths carry the season/episode inside them for tv
            val tvPath = if (type == "tv") {
                val s = season ?: "1"
                val e = episode ?: "1"
                "/tv/$tmdb/$s/$e" to e
            } else {
                "/movie/$tmdb" to "1"
            }
            val headers = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Referer" to "https://player.vidzee.wtf/",
                "Accept" to "application/json"
            )

            // server candidates: the original-audio server on the english
            // embeds, plus every "v{n}:{language}" prefix (per-title version)
            val servers = ArrayList<String>()
            if (language == "English") servers.add("dcloud")
            (1..8).forEach { v -> servers.add("v$v:$language") }

            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
            servers.amap { server ->
                runCatching {
                    val sParam = java.net.URLEncoder.encode(server, "UTF-8")
                    val res = app.get(
                        "$CORE/streams${tvPath.first}?s=$sParam&e=${tvPath.second}",
                        headers = headers
                    )
                    val payload = parseSealed(res.text) ?: return@runCatching
                    val streamUrl = payload.optString("url").takeIf { it.startsWith("http") }
                        ?: return@runCatching
                    // the CDN only serves the manifest with this referer
                    val cdnHeaders = LinkedHashMap<String, String>()
                    val refererHeader = payload.optJSONObject("headers")?.optString("Referer")
                    if (!refererHeader.isNullOrBlank()) cdnHeaders["Referer"] = refererHeader
                    val label = buildString {
                        append("VidZee · ")
                        append(payload.optString("language").takeIf { it.isNotBlank() } ?: language)
                    }
                    val isHls = streamUrl.substringBefore("?").endsWith(".m3u8")
                    emitLink(
                        name, label, streamUrl,
                        if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                        quality = heightOf(payload.optString("quality")),
                        headers = cdnHeaders,
                        localSeen = seenUrls, callback = callback
                    )
                }
            }

            // subtitle catalogue: keep the first track of every language
            val res = runCatching {
                app.get("$CORE/subs${tvPath.first}", headers = headers)
            }.getOrNull() ?: return
            val arr = runCatching { JSONArray(res.text) }.getOrNull() ?: return
            val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
            val seenLabels = java.util.Collections.synchronizedSet(HashSet<String>())
            for (i in 0 until arr.length()) {
                val sub = arr.optJSONObject(i) ?: continue
                val label = sub.optString("label").takeIf { it.isNotBlank() } ?: "Subtitles"
                if (!seenLabels.add(label.lowercase())) continue
                pushSub(label, sub.optString("file"), seen = seenSubs, subtitleCallback = subtitleCallback)
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Bingr  (bingr.st/watch/{movie|tv}/{tmdb}[/s/e])
//
// Every watch page embeds a sealed source payload
//   v1.<base64url(nonce || ciphertext)>
// unlocked by a fixed-key keystream PRNG (seeded from the nonce) whose
// first 12 bytes are the seed nonce. The payload holds one provider's
// streams, the server list and a short-lived token; each server then
// answers
//   GET /api/sources?kind={movie|tv}&tmdb={id}[&s=&e=]&t={token}&provider={id}
// with the same sealed shape. Multi-audio lanes carry a language field
// per stream (Prism: English/Hindi/Tamil/Telugu).
// ─────────────────────────────────────────────────────────────

class Bingr : ExtractorApi() {
    override var name = "Bingr"
    override var mainUrl = "https://bingr.st"
    override val requiresReferer = false

    companion object {
        private const val SEAL_KEY = "vY7#qL2!mZ9@wK4\$"
        private val PAYLOAD_RE = Regex("""v1\.([A-Za-z0-9_-]{100,})""")
        private val TOKEN_RE = Regex("""token\\*":\\*"([A-Za-z0-9_.-]{10,60})""")
    }

    /**
     * The keystream: four seeds derive from the seal key and the nonce
     * through an FNV-style hash, then a small PRNG produces one keystream
     * byte per output position (all arithmetic uint32).
     */
    private fun unscramble(ct: ByteArray, nonce: ByteArray): ByteArray {
        val key = SEAL_KEY.toByteArray(Charsets.ISO_8859_1)
        val seeds = LongArray(4)
        for (i in 0 until 4) {
            var h = 0x811c9dc5L xor ((0x9e3779b9L * i) and 0xFFFFFFFFL)
            for (c in key) h = ((h xor (c.toLong() and 0xFF)) * 0x1000193L) and 0xFFFFFFFFL
            for (b in nonce) h = ((h xor (b.toLong() and 0xFF)) * 0x1000193L) and 0xFFFFFFFFL
            seeds[i] = h
        }
        var n = seeds[0]
        var l = seeds[1]
        var a = seeds[2]
        var s = seeds[3]
        val out = ByteArray(ct.size)
        var stream = 0L
        for (i in ct.indices) {
            if (i and 3 == 0) {
                var value = (n + l) and 0xFFFFFFFFL
                n = (l xor (l ushr 9)) and 0xFFFFFFFFL
                l = (a + ((a shl 3) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                val rotated = ((a shl 21) and 0xFFFFFFFFL) or (a ushr 11)
                s = (s + 1) and 0xFFFFFFFFL
                value = (value + s) and 0xFFFFFFFFL
                a = (rotated + value) and 0xFFFFFFFFL
                stream = value
            }
            out[i] = (ct[i].toInt() xor ((stream shr ((i and 3) * 8)).toInt() and 0xFF)).toByte()
        }
        return out
    }

    /** sealed "v1.<b64url>" -> decrypted JSON object */
    private fun decodeSealed(sealed: String): JSONObject? {
        val data = b64UrlDecode(sealed) ?: return null
        if (data.size <= 12) return null
        val plain = String(unscramble(data.copyOfRange(12, data.size), data.copyOfRange(0, 12)), Charsets.UTF_8)
        val start = plain.indexOf('{')
        val end = plain.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(plain.substring(start, end + 1)) }.getOrNull()
    }

    private suspend fun emitStreams(
        payload: JSONObject,
        backend: String,
        seenUrls: MutableSet<String>,
        seenSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val streams = payload.optJSONArray("streams") ?: return
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val streamUrl = s.optString("url").takeIf { it.startsWith("http") } ?: continue
            val language = s.optString("language").takeIf { it.isNotBlank() }
            val quality = s.optString("quality").takeIf { it.isNotBlank() }
            val label = buildString {
                append("Bingr · ")
                append(backend)
                if (!language.isNullOrBlank()) append(" · $language")
                if (!quality.isNullOrBlank()) append(" · $quality")
            }
            val isHls = s.optString("type") == "hls" || streamUrl.substringBefore("?").endsWith(".m3u8")
            runCatching {
                emitLink(
                    name, label, streamUrl,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                    quality = heightOf(quality),
                    localSeen = seenUrls, callback = callback
                )
            }
            s.optJSONArray("subtitles")?.let { subs ->
                for (k in 0 until subs.length()) {
                    val sub = subs.optJSONObject(k) ?: continue
                    pushSub(
                        sub.optString("label").ifBlank { sub.optString("lang") },
                        sub.optString("url"),
                        seen = seenSubs, subtitleCallback = subtitleCallback
                    )
                }
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val m = Regex("""/watch/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
                .find(url.substringBefore("?")) ?: return
            val type = m.groupValues[1]
            val tmdb = m.groupValues[2]
            val season = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() } ?: "1"
            val episode = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() } ?: "1"

            val headers = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                "Referer" to "$mainUrl/"
            )
            val page = runCatching { app.get(url, headers = headers) }.getOrNull() ?: return
            val html = page.text

            val sealed = PAYLOAD_RE.find(html)?.groupValues?.get(1) ?: return
            val payload = decodeSealed(sealed) ?: return
            val token = TOKEN_RE.find(html)?.groupValues?.get(1)

            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
            val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())

            // the server baked into the page
            val backend = payload.optJSONObject("provider")?.optString("label")
                ?.takeIf { it.isNotBlank() } ?: "Edge"
            emitStreams(payload, backend, seenUrls, seenSubs, subtitleCallback, callback)

            // every other server through the token api
            val servers = payload.optJSONArray("servers") ?: return
            val query = if (type == "tv") "&s=$season&e=$episode" else ""
            (0 until servers.length()).toList().amap { i ->
                runCatching {
                    val server = servers.optJSONObject(i) ?: return@runCatching
                    val sid = server.optString("id").takeIf { it.isNotBlank() } ?: return@runCatching
                    val label = server.optString("label").takeIf { it.isNotBlank() } ?: sid
                    if (token.isNullOrBlank()) return@runCatching
                    val res = app.get(
                        "$mainUrl/api/sources?kind=$type&tmdb=$tmdb$query&t=" +
                            java.net.URLEncoder.encode(token, "UTF-8") +
                            "&provider=" + java.net.URLEncoder.encode(sid, "UTF-8"),
                        headers = headers + mapOf("Accept" to "application/json")
                    )
                    val body = PAYLOAD_RE.find(res.text)?.groupValues?.get(1) ?: return@runCatching
                    decodeSealed(body)?.let {
                        emitStreams(it, label, seenUrls, seenSubs, subtitleCallback, callback)
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Way2Movies  (scraper.way2movies.fun/{movie|tv}/{tmdb}[/s/e])
//
// The scraper answers every server id with direct, signed multi-audio
// MP4 files:
//   GET /server/{id}/{movie|tv}/{tmdb}[/s/e]  (Origin + Referer of the
//   site required) -> {"media_urls": [...], "quality": "1080p",
//                      "languages": ["Original Audio","Hindi",...]}
// Verified live: server 31 answers with the language list of the file.
// ─────────────────────────────────────────────────────────────

class Way2Movies : ExtractorApi() {
    override var name = "Way2Movies"
    override var mainUrl = "https://scraper.way2movies.fun"
    override val requiresReferer = false

    companion object {
        /** every scraper server; failures are per-server and expected */
        private val SERVERS = listOf(31, 39, 42, 74)

        private val HEADERS = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Origin" to "https://way2movies.vip",
            "Referer" to "https://way2movies.vip/",
            "Accept" to "application/json"
        )
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // path: /{movie|tv}/{tmdb}[/{season}/{episode}]
            val m = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
                .find(url.substringBefore("?")) ?: return
            val type = m.groupValues[1]
            val tmdb = m.groupValues[2]
            val season = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }
            val episode = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }
            val path = if (type == "tv") "/tv/$tmdb/${season ?: 1}/${episode ?: 1}" else "/movie/$tmdb"

            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
            SERVERS.amap { sid ->
                runCatching {
                    val res = app.get("$mainUrl/server/$sid$path", headers = HEADERS)
                    val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return@runCatching
                    val mediaUrls = obj.optJSONArray("media_urls") ?: return@runCatching
                    if (mediaUrls.length() == 0) return@runCatching

                    val quality = obj.optString("quality").takeIf { it.isNotBlank() }
                    // audio languages of the file, e.g. Hindi / Tamil / Telugu
                    val audio = ArrayList<String>()
                    obj.optJSONArray("languages")?.let { langs ->
                        for (i in 0 until langs.length()) {
                            val l = langs.optString(i).trim()
                            if (l.isNotBlank() && !l.equals("Original Audio", true) && l !in audio) {
                                audio.add(l)
                            }
                        }
                    }
                    val label = buildString {
                        append("Way2Movies · Server $sid")
                        if (!quality.isNullOrBlank()) append(" · $quality")
                        if (audio.isNotEmpty()) append(" · ${audio.take(3).joinToString("/")}")
                    }
                    for (i in 0 until mediaUrls.length()) {
                        val link = mediaUrls.optString(i).takeIf { it.startsWith("http") } ?: continue
                        emitLink(
                            name, label, link, ExtractorLinkType.VIDEO,
                            quality = heightOf(quality),
                            localSeen = seenUrls, callback = callback
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vumeto  (player.vumeto.live/embed/{movie|tv}/{tmdb}[/s/e])
//
// The embed document mints a one-shot session (meta vumeto-session);
// the resolve endpoint wants it as a header:
//   GET /_player/resolve?type={movie|tv}&id={tmdb}[&season=&episode=]
//       &provider=auto&mode=all   (X-Vumeto-Session: <session>)
//   -> {"sources": [{url, type, quality, language, provider,
//                    subtitles: [{url, lang, label}]}]}
// Only absolute urls are playable outside the iframe - player-relative
// lanes are dropped. A stale session is retried once with a fresh one.
// ─────────────────────────────────────────────────────────────

class Vumeto : ExtractorApi() {
    override var name = "Vumeto"
    override var mainUrl = "https://player.vumeto.live"
    override val requiresReferer = false

    companion object {
        private val PROVIDER_LABELS = mapOf(
            "uwu" to "Kumo", "stream-library" to "Astra", "moviebox-0930" to "Orion",
            "streamm4u" to "Flux", "vidy-miami" to "Vega", "aniembed" to "Zen"
        )

        private val SESSION_RE = Regex("""name="vumeto-session"[^>]*content="([^"]+)"""")
    }

    private fun providerLabel(raw: String): String {
        val key = raw.trim().lowercase()
        return PROVIDER_LABELS[key] ?: raw.trim().takeIf { it.isNotBlank() } ?: "Lane"
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val m = Regex("""/embed/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
                .find(url.substringBefore("?")) ?: return
            val type = m.groupValues[1]
            val tmdb = m.groupValues[2]
            val season = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }
            val episode = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }

            val headers = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                "Referer" to "https://vumeto.live/"
            )

            // one resolve attempt with a fresh session, retried once
            suspend fun resolveOnce(): JSONArray? {
                val page = runCatching { app.get(url, headers = headers) }.getOrNull() ?: return null
                val session = SESSION_RE.find(page.text)?.groupValues?.get(1) ?: return null
                val query = if (type == "tv") "&season=${season ?: 1}&episode=${episode ?: 1}" else ""
                val res = runCatching {
                    app.get(
                        "$mainUrl/_player/resolve?type=$type&id=$tmdb$query&provider=auto&mode=all",
                        headers = mapOf(
                            "User-Agent" to DESKTOP_UA,
                            "Accept" to "application/json, text/plain, */*",
                            "Referer" to "$mainUrl/",
                            "Origin" to mainUrl,
                            "X-Vumeto-Session" to session
                        )
                    )
                }.getOrNull() ?: return null
                return runCatching { JSONObject(res.text).optJSONArray("sources") }.getOrNull()
            }

            val sources = resolveOnce() ?: resolveOnce() ?: return
            if (sources.length() == 0) return

            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
            val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                // player-relative urls need the iframe session -> not playable
                val streamUrl = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                val provider = providerLabel(s.optString("provider"))
                val language = s.optString("language").takeIf { it.isNotBlank() }
                val quality = s.optString("quality").takeIf { it.isNotBlank() }
                val label = buildString {
                    append("Vumeto · $provider")
                    if (!language.isNullOrBlank() && !language.equals("Original", true)) append(" · $language")
                    if (!quality.isNullOrBlank()) append(" · $quality")
                }
                val isMp4 = s.optString("type") == "mp4" || streamUrl.substringBefore("?").endsWith(".mp4")
                runCatching {
                    emitLink(
                        name, label, streamUrl,
                        if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                        quality = heightOf(quality),
                        localSeen = seenUrls, callback = callback
                    )
                }
                s.optJSONArray("subtitles")?.let { subs ->
                    for (k in 0 until subs.length()) {
                        val sub = subs.optJSONObject(k) ?: continue
                        pushSub(
                            sub.optString("label").ifBlank { sub.optString("lang") },
                            sub.optString("url"),
                            seen = seenSubs, subtitleCallback = subtitleCallback
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// VidGold  (player.vidgold.net/embed/{movie|tv}/{tmdb}[/s/e])
//
// The player resolves through the JSON api beside its embed page:
//   GET g.vidgold.vip/{movie|tv}?id={tmdb}&mode=json&sources={lane}
//       [&season=&episode=]   (Sec-Ch-Ua header is mandatory)
//   -> {"source": {label, qualities: [{quality, url, type}], url},
//       "subtitles": [{label, file}]}
// Seven lanes (Aurum s1, Sovereign s4, Bullion s2, Ingot s3, Nugget s5,
// Doubloon s7, Gilt s6). Dubbed audio: /vd/v1/<b64url key>/langs lists
// the dubs of the title; the Ingot lane is asked again with
// hevc=1&audio={code} and the reply only counts when its source.audio
// confirms the requested dub.
// ─────────────────────────────────────────────────────────────

class VidGold : ExtractorApi() {
    override var name = "VidGold"
    override var mainUrl = "https://player.vidgold.net"
    override val requiresReferer = false

    companion object {
        private const val API = "https://g.vidgold.vip"

        /** lane key -> the name the player shows */
        private val LANES = listOf(
            "s1" to "Aurum", "s4" to "Sovereign", "s2" to "Bullion",
            "s3" to "Ingot", "s5" to "Nugget", "s7" to "Doubloon", "s6" to "Gilt"
        )

        /** the only lane dubbed audio is served from */
        private const val DUB_LANE = "s3"
        private const val DUB_LANE_LABEL = "Ingot"
        private const val MAX_DUBS = 12
    }

    /** the api rejects requests without the full browser identity */
    private fun apiHeaders(embedUrl: String): Map<String, String> = mapOf(
        "User-Agent" to DESKTOP_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to mainUrl,
        "Referer" to embedUrl,
        "Sec-Ch-Ua" to "\"Chromium\";v=\"134\", \"Not:A-Brand\";v=\"24\", \"Google Chrome\";v=\"134\"",
        "Sec-Ch-Ua-Mobile" to "?0",
        "Sec-Ch-Ua-Platform" to "\"macOS\"",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "cross-site"
    )

    /** the dub catalog key: the title coordinates in url-safe base64 */
    private fun dubKey(type: String, tmdb: String, season: String?, episode: String?): String {
        val raw = if (type == "tv") "tv:$tmdb:${season ?: 1}:${episode ?: 1}" else "movie:$tmdb::"
        return b64UrlEncode(raw.toByteArray(Charsets.UTF_8))
    }

    private suspend fun emitLane(
        obj: JSONObject,
        backend: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val source = obj.optJSONObject("source") ?: return
        val label = source.optString("label").takeIf { it.isNotBlank() } ?: backend
        val qualities = source.optJSONArray("qualities")
        if (qualities != null && qualities.length() > 0) {
            for (i in 0 until qualities.length()) {
                val q = qualities.optJSONObject(i) ?: continue
                val link = q.optString("url").takeIf { it.startsWith("http") } ?: continue
                val quality = q.optString("quality").takeIf { it.isNotBlank() }
                val kind = q.optString("type")
                val isMp4 = kind == "mp4" || link.substringBefore("?").endsWith(".mp4")
                runCatching {
                    emitLink(
                        name, "VidGold · $label${quality?.let { " · $it" } ?: ""}", link,
                        if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                        quality = heightOf(quality),
                        localSeen = seenUrls, callback = callback
                    )
                }
            }
        } else {
            val link = source.optString("url").takeIf { it.startsWith("http") } ?: return
            val isMp4 = link.substringBefore("?").endsWith(".mp4")
            runCatching {
                emitLink(
                    name, "VidGold · $label", link,
                    if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                    localSeen = seenUrls, callback = callback
                )
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val m = Regex("""/embed/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
                .find(url.substringBefore("?")) ?: return
            val type = m.groupValues[1]
            val tmdb = m.groupValues[2]
            val season = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }
            val episode = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }
            val seasonQuery = if (type == "tv") "&season=${season ?: 1}&episode=${episode ?: 1}" else ""
            val headers = apiHeaders(url.substringBefore("?"))

            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
            val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())

            // every lane in parallel
            suspend fun lane(laneKey: String, laneLabel: String): JSONObject? {
                val res = runCatching {
                    app.get("$API/$type?id=$tmdb&mode=json&sources=$laneKey$seasonQuery", headers = headers)
                }.getOrNull() ?: return null
                return runCatching { JSONObject(res.text) }.getOrNull()
            }

            LANES.amap { (laneKey, laneLabel) ->
                runCatching {
                    val obj = lane(laneKey, laneLabel) ?: return@runCatching
                    emitLane(obj, laneLabel, seenUrls, callback)
                    // subtitle catalogue rides on every lane response
                    obj.optJSONArray("subtitles")?.let { subs ->
                        for (i in 0 until subs.length()) {
                            val sub = subs.optJSONObject(i) ?: continue
                            pushSub(
                                sub.optString("label").takeIf { it.isNotBlank() }
                                    ?: sub.optString("source"),
                                sub.optString("file").takeIf { it.startsWith("http") },
                                seen = seenSubs, subtitleCallback = subtitleCallback
                            )
                        }
                    }
                }
            }

            // dubbed audio: the dub catalog names the audio codes of the
            // title, the dub lane confirms each one in its reply
            runCatching {
                val res = app.get("$API/vd/v1/${dubKey(type, tmdb, season, episode)}/langs", headers = headers)
                val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return@runCatching
                if (obj.optBoolean("unknown", false) || obj.optBoolean("busy", false) ||
                    obj.optBoolean("off", false)
                ) return@runCatching
                val langs = obj.optJSONArray("langs") ?: return@runCatching
                (0 until minOf(langs.length(), MAX_DUBS)).toList().amap { i ->
                    runCatching {
                        val entry = langs.optJSONObject(i) ?: return@runCatching
                        val code = entry.optString("c").trim().lowercase()
                        val display = entry.optString("n").trim()
                        if (!code.matches(Regex("""[a-z0-9-]{2,24}"""))) return@runCatching
                        val dubRes = app.get(
                            "$API/$type?id=$tmdb&mode=json&sources=$DUB_LANE&hevc=1&audio=" +
                                java.net.URLEncoder.encode(code, "UTF-8") + seasonQuery,
                            headers = headers
                        )
                        val dubObj = runCatching { JSONObject(dubRes.text) }.getOrNull() ?: return@runCatching
                        val source = dubObj.optJSONObject("source") ?: return@runCatching
                        // only a reply that carries the requested audio is the dub
                        if (!source.optString("audio").equals(code, ignoreCase = true)) return@runCatching
                        val label = source.optString("label").takeIf { it.isNotBlank() } ?: DUB_LANE_LABEL
                        val link = (source.optJSONArray("qualities")?.optJSONObject(0)
                            ?.optString("url")?.takeIf { it.startsWith("http") })
                            ?: source.optString("url").takeIf { it.startsWith("http") } ?: return@runCatching
                        val quality = source.optJSONArray("qualities")?.optJSONObject(0)
                            ?.optString("quality")?.takeIf { it.isNotBlank() }
                        val isMp4 = link.substringBefore("?").endsWith(".mp4")
                        emitLink(
                            name, "VidGold · $label · ${display.ifBlank { code }}", link,
                            if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                            quality = heightOf(quality),
                            localSeen = seenUrls, callback = callback
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vidora  (vidora.ac/{movie|tv}/{tmdb}[/s/e])
//
// Two lanes behind the player page:
//  - Aphrodite content edge (cdn.hls.lol): GET /content/{movie|tv}/..
//    with a signed PoW session (X-Az-Id/Ts/Nonce/Tag, AES-256-GCM
//    session envelope). Only signed lookups answer the real master;
//    the edge reports found:true + a title only for stocked ids.
//  - Prism lane (stream.hls.lol/mbox?tmdbId=&type=[&seasonId=&episodeId=]):
//    single-file HLS/DASH/MP4 renditions, one row per audio track with
//    a lang/mode (dub) label.
// Subtitles: natsuki.hls.lol/subs?tmdbId=[&season=&episode=]
// ─────────────────────────────────────────────────────────────

class Vidora : ExtractorApi() {
    override var name = "Vidora"
    override var mainUrl = "https://vidora.ac"
    override val requiresReferer = false

    companion object {
        private const val SITE = "https://vidora.ac"
        private const val CONTENT = "https://cdn.hls.lol"
        private const val STREAM = "https://stream.hls.lol"
        private const val SUBS = "https://natsuki.hls.lol"

        // the content edge's signing protocol
        private const val CHANNEL_KEY_LABEL = "aphrodite.z.v2"
        private const val CHANNEL_SALT_HEX = "9ffe87cc9d08c07d06514dda26178f231461ddd11af17847988e5faccfc61cc7"
        private const val SEAL_KEY_LABEL = "aphrodite-seal-v2"
        private const val CHANNEL = "z"

        private val SITE_HEADERS = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Referer" to "$SITE/",
            "Origin" to SITE
        )
        private val XHR_HEADERS = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to "$SITE/",
            "Origin" to SITE,
            "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
            "sec-ch-ua-mobile" to "?0",
            "sec-ch-ua-platform" to "\"Windows\"",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        )
    }

    /**
     * The signed session gate of the content edge: one session is minted
     * through /content/index and cached until its expiry; lookups carry
     * the X-Az-* signature headers and are retried once on a 401.
     */
    private object Gate {
        private class AzSession(val id: String, val key: ByteArray, val expiresAt: Long)

        @Volatile
        private var current: AzSession? = null

        private fun channelKey(): ByteArray? {
            val salt = hexDecode(CHANNEL_SALT_HEX) ?: return null
            return sha256(CHANNEL_KEY_LABEL.toByteArray(Charsets.UTF_8) + salt)
        }

        private fun aesGcmOpen(key: ByteArray, blob: ByteArray): ByteArray? {
            if (blob.size <= 12) return null
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12))
                cipher.doFinal(blob, 12, blob.size - 12)
            } catch (_: Exception) {
                null
            }
        }

        private suspend fun mint(): AzSession? {
            val key = channelKey() ?: return null
            val ts = System.currentTimeMillis() / 1000
            val nonce = randomHex(8)
            val sig = hexEncode(hmacSha256(key, "v2:$CHANNEL:$ts:$nonce"))
            val res = runCatching {
                app.post(
                    "$CONTENT/content/index",
                    headers = SITE_HEADERS + mapOf(
                        "Accept" to "application/json",
                        "Content-Type" to "application/json"
                    ),
                    json = mapOf("c" to CHANNEL, "ts" to ts, "n" to nonce, "s" to sig)
                )
            }.getOrNull() ?: return null
            val d = runCatching { JSONObject(res.text).optString("d") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return null
            val blob = hexDecode(d) ?: return null
            val seal = hmacSha256(key, "$SEAL_KEY_LABEL|$ts|$nonce")
            val plain = aesGcmOpen(seal, blob) ?: return null
            val payload = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
                ?: return null
            val sid = payload.optString("sid").takeIf { it.isNotBlank() } ?: return null
            val skey = payload.optString("skey").takeIf { it.isNotBlank() }
                ?.let { hexDecode(it) } ?: return null
            val exp = payload.optLong("exp", 0)
            if (exp <= 0) return null
            return AzSession(sid, skey, exp * 1000)
        }

        private suspend fun session(): AzSession? {
            current?.let { if (it.expiresAt - 60_000 > System.currentTimeMillis()) return it }
            return mint()?.also { current = it }
        }

        suspend fun getJson(path: String): JSONObject? {
            var sess = session() ?: return null
            for (attempt in 0 until 2) {
                val ts = System.currentTimeMillis() / 1000
                val nonce = randomHex(8)
                val tag = hexEncode(hmacSha256(sess.key, "v2:${sess.id}:$path:$ts:$nonce"))
                val res = runCatching {
                    app.get(
                        CONTENT + path,
                        headers = SITE_HEADERS + mapOf(
                            "Accept" to "application/json",
                            "X-Az-Id" to sess.id,
                            "X-Az-Ts" to ts.toString(),
                            "X-Az-Nonce" to nonce,
                            "X-Az-Tag" to tag
                        )
                    )
                }.getOrNull() ?: return null
                if (res.code == 401 && attempt == 0) {
                    current = null
                    sess = session() ?: return null
                    continue
                }
                if (!res.isSuccessful) return null
                return runCatching { JSONObject(res.text) }.getOrNull()
            }
            return null
        }
    }

    /** hls.lol lane hosts need the site referer, direct CDN tracks do not */
    private fun isLaneHost(url: String): Boolean {
        val host = try {
            URI(url).host?.lowercase() ?: return false
        } catch (_: Exception) {
            return false
        }
        return host == "hls.lol" || host.endsWith(".hls.lol")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val m = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
                .find(url.substringBefore("?")) ?: return
            val type = m.groupValues[1]
            val tmdb = m.groupValues[2]
            val season = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() } ?: "1"
            val episode = m.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() } ?: "1"

            val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
            val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())

            // subtitles: first track per language
            runCatching {
                val subQuery = if (type == "tv") "&season=$season&episode=$episode" else ""
                val res = app.get("$SUBS/subs?tmdbId=$tmdb$subQuery", headers = XHR_HEADERS)
                val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: return@runCatching
                val subs = obj.optJSONArray("subtitles") ?: return@runCatching
                val seenLangs = HashSet<String>()
                for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i) ?: continue
                    val lang = sub.optString("langCode").ifBlank { sub.optString("language") }
                        .ifBlank { "Subtitles" }
                    if (!seenLangs.add(lang.lowercase())) continue
                    pushSub(lang, sub.optString("url"), seen = seenSubs, subtitleCallback = subtitleCallback)
                }
            }

            // lane 1: the content edge (Aphrodite)
            suspend fun aphroditeLane() = runCatching {
                val path = if (type == "tv") "/content/tv/$tmdb/$season/$episode" else "/content/movie/$tmdb"
                val obj = Gate.getJson(path) ?: return@runCatching
                // the edge answers unknown ids with found:true but no
                // display title - only stocked titles carry one
                if (!obj.optBoolean("found", false)) return@runCatching
                if (obj.optString("title").isBlank()) return@runCatching
                val playlist = obj.optString("url").takeIf { it.startsWith("http") } ?: return@runCatching
                // the CDN serves its own origin as referer
                val origin = urlOrigin(playlist)?.let { "$it/" }
                emitLink(
                    name, "Vidora · Aphrodite", playlist, ExtractorLinkType.M3U8,
                    referer = origin, localSeen = seenUrls, callback = callback
                )
            }

            // lane 2: the Prism player (mbox)
            suspend fun prismLane() = runCatching {
                val query = if (type == "tv") "&seasonId=$season&episodeId=$episode" else ""
                var res = runCatching {
                    app.get("$STREAM/mbox?tmdbId=$tmdb&type=$type$query", headers = XHR_HEADERS)
                }.getOrNull()
                if (res != null && !res.isSuccessful) {
                    res = runCatching {
                        app.get(
                            "$STREAM/mbox?tmdbId=$tmdb&type=$type$query",
                            headers = XHR_HEADERS, interceptor = CloudflareKiller()
                        )
                    }.getOrNull()
                }
                val body = res?.text ?: return@runCatching
                val obj = runCatching { JSONObject(body) }.getOrNull() ?: return@runCatching
                val backend = obj.optString("server").takeIf { it.isNotBlank() } ?: "Prism"
                val tracks = obj.optJSONArray("tracks") ?: return@runCatching
                for (i in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(i) ?: continue
                    val link = track.optString("url").takeIf { it.startsWith("http") } ?: continue
                    val quality = track.optString("quality").takeIf { it.isNotBlank() }
                    val lang = track.optString("lang").takeIf { it.isNotBlank() }
                    val label = buildString {
                        append("Vidora · $backend")
                        if (!lang.isNullOrBlank()) append(" · $lang")
                        if (!quality.isNullOrBlank()) append(" · $quality")
                    }
                    val kind = track.optString("kind").lowercase()
                    val linkType = when {
                        kind.contains("dash") || link.substringBefore("?").endsWith(".mpd") ->
                            ExtractorLinkType.DASH
                        kind.contains("mp4") || link.substringBefore("?").endsWith(".mp4") ->
                            ExtractorLinkType.VIDEO
                        else -> ExtractorLinkType.M3U8
                    }
                    emitLink(
                        name, label, link, linkType,
                        quality = heightOf(quality),
                        referer = if (isLaneHost(link)) "$SITE/" else null,
                        localSeen = seenUrls, callback = callback
                    )
                }
            }

            // both lanes at once - one dead lane never fails the other
            listOf(suspend { aphroditeLane() }, suspend { prismLane() }).amap { it() }
        } catch (_: Exception) {
            // nothing emitted
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vidbolt  (vidbolt.st/{movie|tv}/{id}[/s/e])
//
// The embed page carries window.__VB__ = {servers: [{id, name, flag}]}
// and window.__vbTok. Each server answers
//   GET /api/resolve?type=&id=&hevc=0[&season=&episode=]&only={serverId}
// with { stream: { server, sources: [{url, kind, quality, language}],
//                subtitles: [{label, url}] } } - one call per server gives
// every server's streams, not just the default one the page boots with.
// The urls are signed and play without any referer.
// ─────────────────────────────────────────────────────────────

class Vidbolt : ExtractorApi() {
    override var name = "Vidbolt"
    override var mainUrl = "vidbolt" // matches vidbolt.xyz / vidbolt.st
    override val requiresReferer = false

    private fun apiHeaders(tok: String, pageUrl: String): Map<String, String> = mapOf(
        "User-Agent" to DESKTOP_UA,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to pageUrl,
        "x-vb-token" to tok,
        "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin"
    )

    private suspend fun emitStream(
        stream: JSONObject,
        serverLabel: String,
        seenUrls: MutableSet<String>,
        seenSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        stream.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                pushSub(
                    s.optString("label").takeIf { it.isNotBlank() },
                    s.optString("url").takeIf { it.isNotBlank() },
                    seen = seenSubs, subtitleCallback = subtitleCallback
                )
            }
        }

        val sources = stream.optJSONArray("sources") ?: return
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val link = s.optString("url").takeIf { it.startsWith("http") } ?: continue
            val quality = s.optString("quality").takeIf { it.isNotBlank() }
            val language = s.optString("language").takeIf { it.isNotBlank() }
            val label = buildString {
                append("Vidbolt · $serverLabel")
                if (!language.isNullOrBlank()) append(" · $language")
                if (!quality.isNullOrBlank()) append(" · $quality")
            }
            emitLink(
                "Vidbolt", label, link,
                if (s.optString("kind") == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                quality = quality?.let { getQualityFromName(it) },
                localSeen = seenUrls, callback = callback
            )
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val parts = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""")
            .find(url.substringBefore("?"))?.groupValues ?: return
        val type = parts[1]
        val id = parts[2]
        val pageUrl = url.substringBefore("?")

        val embedHtml = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "https://m1.multimovies.living/",
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site"
                )
            ).text
        }.getOrNull() ?: return
        val tok = Regex("""window\.__vbTok\s*=\s*"([^"]+)"""").find(embedHtml)?.groupValues?.get(1)
            ?: return

        // the server list the page boots with ({id, name, flag} per server)
        val serverIds = ArrayList<Pair<String, String>>() // id -> display name
        Regex("""window\.__VB__\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
            .find(embedHtml)?.groupValues?.get(1)?.let { cfgText ->
                runCatching {
                    val cfg = JSONObject(cfgText)
                    cfg.optJSONArray("servers")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val s = arr.optJSONObject(i) ?: continue
                            val sid = s.optString("id").takeIf { it.isNotBlank() } ?: continue
                            val sname = s.optString("name").takeIf { it.isNotBlank() } ?: sid
                            serverIds.add(sid to sname)
                        }
                    }
                }
            }

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

        suspend fun resolve(extra: String, fallbackLabel: String) {
            val seasonPart = if (type == "tv") {
                "&season=${parts.getOrNull(3)}&episode=${parts.getOrNull(4)}"
            } else ""
            val api = "$origin/api/resolve?type=$type&id=$id&hevc=0$seasonPart$extra"
            val res = runCatching {
                app.get(api, headers = apiHeaders(tok, pageUrl)).text
            }.getOrNull() ?: return
            val obj = runCatching { JSONObject(res) }.getOrNull() ?: return
            val stream = obj.optJSONObject("stream") ?: return
            emitStream(
                stream, stream.optString("server").ifBlank { fallbackLabel },
                seenUrls, seenSubs, subtitleCallback, callback
            )
        }

        if (serverIds.isEmpty()) {
            // no server list on the page - ask for the default stream only
            resolve("", "Vidbolt")
            return
        }

        // one resolve call per server - all servers in parallel
        serverIds.amap { (sid, sname) ->
            runCatching { resolve("&only=$sid", sname) }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vidrift  (embed.vidrift.net/embed/movie/{id} | /embed/tv/{id}/{s}/{e})
//
// The embed page is server rendered and carries two inline scripts:
//   var subtitleTracks = [...];  var embedMeta = {...};
// embedMeta holds the playbackToken, the direct bigbang manifests and the
// provider hints. Every other provider answers
//   GET /api/source/{movie|tv path}?token=&provider=&parent=
// with { streams: [{name, url, proxyUrl, provider, type}], subtitles: [] }.
// The page and the api both sit behind a WAF that wants the full browser
// header set (sec-ch-ua, sec-fetch, ...) and HTTP/2.
// ─────────────────────────────────────────────────────────────

class Vidrift : ExtractorApi() {
    override var name = "Vidrift"
    override var mainUrl = "https://embed.vidrift.net"
    override val requiresReferer = true

    companion object {
        private const val PARENT = "m1.multimovies.living"

        /** base cascade order from the player script */
        private val BASE_PROVIDERS = listOf(
            "orion", "vela", "titan", "atlas", "lyra", "iarch"
        )

        /** opt-in names the player may seed or the page may hint at */
        private val SEEDED_PROVIDERS = listOf(
            "saturn", "mars", "vega", "quasar", "night", "turbo", "prime",
            "cine", "comet", "star", "earth", "selfhost", "vexon", "evion"
        )

        /** display names from the player's own providerLabel() map */
        private val SERVER_LABELS = mapOf(
            "bigbang" to "BigBang", "polaris" to "Polaris", "vexon" to "Vexon",
            "evion" to "Evion", "orion" to "Orion", "prime" to "Prime",
            "turbo" to "Turbo", "selfhost" to "Direct", "cine" to "Cine",
            "comet" to "Comet", "atlas" to "Atlas", "anime" to "Anime",
            "animedub" to "Anime Dub", "titan" to "Titan", "lyra" to "Lyra",
            "vela" to "Vela", "iarch" to "Hindi", "rigel" to "Rigel",
            "saturn" to "Saturn", "mars" to "Mars", "vega" to "Vega",
            "quasar" to "Quasar", "night" to "Night", "star" to "Star",
            "earth" to "Earth"
        )

        /** header shape the WAF in front of /api/source accepts */
        private val xhrHeaders = mapOf(
            "User-Agent" to DESKTOP_UA,
            "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
            "sec-ch-ua-mobile" to "?0",
            "sec-ch-ua-platform" to "\"Windows\"",
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        )
    }

    /** relative urls (/api/..., proxy paths) live on the embed host */
    private fun absolutize(url: String?): String? = when {
        url.isNullOrBlank() || url == "null" -> null
        url.startsWith("http") -> url
        url.startsWith("/") -> "$mainUrl$url"
        else -> null
    }

    private fun serverLabel(raw: String?): String {
        val r = raw?.trim()?.takeIf { it.isNotBlank() } ?: return "Vidrift"
        return SERVER_LABELS[r.lowercase()] ?: r.replaceFirstChar { it.uppercase() }
    }

    /** one sub track entry from any of the three subtitle sources */
    private suspend fun pushSub(
        o: JSONObject,
        subtitleCallback: (SubtitleFile) -> Unit,
        seen: MutableSet<String>
    ) {
        val u = absolutize(o.optString("url").takeIf { it.isNotBlank() && it != "null" }) ?: return
        if (!seen.add(u)) return
        val label = o.optString("label").ifBlank {
            o.optString("lang").ifBlank { o.optString("code").ifBlank { "Subtitle" } }
        }
        // /api/subtitles sits behind the same WAF: it 403s anything without a
        // browser UA + the embed as referer, so the player's headers ride along
        runCatching {
            subtitleCallback(
                newSubtitleFile(label, u) {
                    this.headers = mapOf(
                        "User-Agent" to DESKTOP_UA,
                        "Referer" to "$mainUrl/"
                    )
                }
            )
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // 1. embed page -> subtitleTracks + embedMeta (token, baked links, hints)
        val docHeaders = mapOf(
            "User-Agent" to DESKTOP_UA,
            "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
            "sec-ch-ua-mobile" to "?0",
            "sec-ch-ua-platform" to "\"Windows\"",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to "https://$PARENT/",
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "cross-site",
            "Upgrade-Insecure-Requests" to "1"
        )
        var page = runCatching { app.get(url, headers = docHeaders) }.getOrNull()
        if (page != null && (page.text.contains("Just a moment") || page.text.contains("challenge-platform"))) {
            // rare interstitial challenge - clear it and retry once
            runCatching { page = app.get(url, headers = docHeaders, interceptor = CloudflareKiller()) }.getOrNull()
        }
        val html = page?.text ?: return

        val meta = runCatching {
            JSONObject(
                Regex("var\\s+embedMeta\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
                    .find(html)?.groupValues?.getOrNull(1) ?: return
            )
        }.getOrNull() ?: return

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())

        suspend fun emitLink(
            label: String,
            streamUrl: String?,
            isMp4: Boolean,
            noReferer: Boolean,
            quality: Int = Qualities.Unknown.value
        ) {
            val u = absolutize(streamUrl) ?: return
            if (!seenUrls.add(u)) return
            runCatching {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "Vidrift · $label",
                        url = u,
                        type = if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                    ) {
                        this.quality = quality
                        // rigel mp4s 429 with any Referer (browser no-referrer
                        // policy); everything else needs the embed as referer
                        this.referer = if (noReferer) "" else "$mainUrl/"
                        this.headers = if (noReferer) mapOf(
                            "User-Agent" to DESKTOP_UA
                        ) else mapOf(
                            "User-Agent" to DESKTOP_UA,
                            "Referer" to "$mainUrl/"
                        )
                    }
                )
            }
        }

        // 2. page subtitle tracks (all languages)
        runCatching {
            Regex("var\\s+subtitleTracks\\s*=\\s*(\\[.*?\\]);", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.getOrNull(1)
        }.getOrNull()?.let { arrTxt ->
            runCatching { JSONArray(arrTxt) }.getOrNull()?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { pushSub(it, subtitleCallback, seenSubs) }
                }
            }
        }

        // 3. baked links the page already knows (no API needed)
        suspend fun emitBaked(label: String, key: String) {
            emitLink(label, meta.optString(key).takeIf { it.isNotBlank() && it != "null" }, false, false)
        }
        emitBaked("BigBang", "bigbangUrl")
        emitBaked("BigBang 2", "bigbangFallback")
        emitBaked("BigBang 3", "bigbangLast")
        emitBaked("Evion", "evionUrl")
        emitBaked("Vexon", "vexonUrl")
        emitBaked("Selfhost", "selfhostUrl")

        meta.optJSONArray("bigbangSubtitles")?.let { subs ->
            for (i in 0 until subs.length()) {
                subs.optJSONObject(i)?.let { pushSub(it, subtitleCallback, seenSubs) }
            }
        }

        // pre-warmed orion stream list (lookup-cache hit)
        meta.optJSONArray("orionStreams")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                if (!seenUrls.add(u)) continue
                val kind = s.optString("type")
                runCatching {
                    callback(
                        newExtractorLink(
                            source = name, name = "Vidrift · Orion", url = u,
                            type = if (kind == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$mainUrl/"
                            this.headers = mapOf(
                                "User-Agent" to DESKTOP_UA,
                                "Referer" to "$mainUrl/"
                            )
                        }
                    )
                }
            }
        }

        val token = meta.optString("playbackToken").takeIf { it.isNotBlank() }
        if (token != null) {
            // 4. provider cascade, exactly the order the player builds:
            //    base list, rigel spliced in when embedMeta.rigel is set,
            //    seeded names + the hinted provider on top.
            val providers = mutableListOf<String>()
            providers.addAll(BASE_PROVIDERS)
            if (meta.optInt("rigel", 0) > 0) providers.add(0, "rigel")
            providers.addAll(SEEDED_PROVIDERS)
            meta.optString("provider").trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() && it.matches(Regex("[a-z0-9_-]+")) }
                ?.let { hinted ->
                    providers.remove(hinted)
                    providers.add(0, hinted)
                }
            // providers disabled for this title; the hinted one survives anyway
            val off = HashSet<String>()
            meta.optJSONArray("off")?.let { arr ->
                for (i in 0 until arr.length()) off.add(arr.optString(i))
            }
            val cascade = providers.filter { it !in off || it == meta.optString("provider") }

            val path = url.removePrefix("$mainUrl/embed/")
                .removePrefix("/embed/").trimEnd('/')
            val parent = meta.optString("parent").takeIf { it.isNotBlank() } ?: PARENT

            for (provider in cascade) {
                val apiUrl = "$mainUrl/api/source/$path?token=" +
                    java.net.URLEncoder.encode(token, "UTF-8") +
                    "&provider=$provider&parent=$parent" +
                    // non-HEVC player hint, same as the site's own player sends
                    "&hevc=0"
                val apiHeaders = xhrHeaders + mapOf("Origin" to mainUrl, "Referer" to url)
                var res = runCatching { app.get(apiUrl, headers = apiHeaders) }.getOrNull()
                // WAF hard day: a plain retry through the CF solver
                if (res != null && !res.isSuccessful) {
                    res = runCatching {
                        app.get(apiUrl, headers = apiHeaders, interceptor = CloudflareKiller())
                    }.getOrNull()
                }
                if (res == null || !res.isSuccessful) continue

                val obj = runCatching { JSONObject(res.text) }.getOrNull() ?: continue
                if (!obj.optBoolean("success", false)) continue

                obj.optJSONArray("subtitles")?.let { subs ->
                    for (i in 0 until subs.length()) {
                        subs.optJSONObject(i)?.let { pushSub(it, subtitleCallback, seenSubs) }
                    }
                }

                val server = serverLabel(obj.optString("source").ifBlank { provider })
                val maxRes = obj.optInt("maxRes", 0).takeIf { it > 0 }

                val streams = obj.optJSONArray("streams") ?: continue
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val direct = s.optString("url").ifBlank { s.optString("proxyUrl") }
                    val audio = s.optString("name").takeIf { it.isNotBlank() }
                        ?.replace(Regex("^[^·]+·\\s*"), "") // "Rigel · Hindi" -> "Hindi"
                    val isMp4 = s.optString("type") == "mp4"
                    val prov = serverLabel(s.optString("provider").ifBlank { server })
                    val base = if (audio.isNullOrBlank()) prov else "$prov $audio"

                    // rigel mp4s are fetched no-referrer by the player (429 otherwise)
                    val noReferer = isMp4 && s.optBoolean("direct", false) &&
                        prov.lowercase() == "rigel"

                    emitLink(base, direct, isMp4, noReferer, maxRes ?: Qualities.Unknown.value)

                    // mp4 quality ladder: every rung is its own link
                    s.optJSONArray("rungs")?.let { rungs ->
                        for (r in 0 until rungs.length()) {
                            val rung = rungs.optJSONObject(r) ?: continue
                            val h = rung.optInt("height", 0)
                            val quality = if (h > 0) getQualityFromName("${h}p") else Qualities.Unknown.value
                            emitLink("$base ${h}p", rung.optString("url"), true, noReferer, quality)
                        }
                    }
                }
            }
        }

        // 5. last resort: nothing came out of the API chain (token expired,
        //    hard WAF day) - load the auto-playing page in a WebView and
        //    intercept the manifest it starts playing.
        if (seenUrls.isEmpty()) {
            runCatching {
                val req = WebViewResolver(
                    interceptUrl = Regex("https?://.*\\.(?:m3u8|mp4)(?:\\?|#|$)"),
                    userAgent = null,
                    useOkhttp = false,
                    timeout = 45_000L
                ).resolveUsingWebView(url = url, referer = "https://$PARENT/").first
                    ?: return@runCatching
                val streamUrl = req.url.toString()
                val isMp4 = streamUrl.substringBefore('?').endsWith(".mp4")
                callback(
                    newExtractorLink(
                        source = name, name = "Vidrift", url = streamUrl,
                        type = if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf(
                            "User-Agent" to (req.header("User-Agent") ?: DESKTOP_UA),
                            "Referer" to (req.header("Referer")?.takeIf { it.isNotBlank() } ?: "$mainUrl/")
                        )
                    }
                )
            }
        }
    }
}
