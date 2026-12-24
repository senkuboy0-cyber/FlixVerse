package com.flixhub

import android.util.Base64
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Third-party embed extractors used by the VersePlay server buttons, plus the
 * sealed HDPlay4u player. Each one takes the iframe url flixhub.us would load
 * and turns it into direct video + subtitle links.
 *
 * - VSharedPlayer  vsembed.com / filesunny-play.com / todayfiles-play.com
 * - StreamHG       packed JWPlayer pages behind rotating mirrors
 * - Vidara         /e/{code} pages with a JSON stream api
 * - HDPlay4U       sealed __PA_PLAY__ player (proof of work + XOR)
 */

private val mapper = jacksonObjectMapper().apply {
    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
}

private fun urlOrigin(url: String): String? = try {
    val u = java.net.URI(url)
    "${u.scheme}://${u.host}"
} catch (_: Exception) {
    null
}

// =====================================================================================
// VSharedPlayer - the vsembed / filesunny / todayfiles embed family
// =====================================================================================

/**
 * One shared player codebase behind three hosts. Two requests per video:
 *
 * 1. GET /api/stream?s={code}&ld=1
 *      -> {data: {title, subtitles: [{lang, label, url}], ...}}   (metadata + VTT subs)
 * 2. GET /api/stream/tracking?c={c}&ld=1&transport=body
 *      where c = AES-CBC(slug) with the key/iv below, and the answer carries
 *      the sealed stream config in the x-tracking response header, decrypted
 *      with the same key/iv:
 *      {stream: {hls, tiktok, tiktok_alt}, ...}
 *
 * Key and iv are derived from fixed char tables (hex codepoints), the iv also
 * mixes in the embed hostname.
 */
open class VSharedPlayer : ExtractorApi() {
    override var name = "VShared"
    override var mainUrl = "https://vsembed.com"
    override val requiresReferer = false

    // hex codepoints of the key table, first 32 chars (constant - the trailing
    // day counter never enters this slice)
    private val keyHex = "1d54a1d53c1d56e1d6811d53c1d6831d"

    // hex codepoints of the salt table (29 chars); the hostname hex follows
    private val saltHex = "1f5101f5dd1f5111f6aa1f6e126a1"

    private fun ivHex(host: String): String {
        val hostHex = host.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val combined = saltHex + hostHex
        return if (combined.length > 32) combined.substring(0, 32) else combined.padEnd(32, '0')
    }

    private fun cipher(opMode: Int, host: String): Cipher =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(
                opMode,
                SecretKeySpec(hexBytes(keyHex), "AES"),
                IvParameterSpec(hexBytes(ivHex(host)))
            )
        }

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun bytesHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    /** AES-CBC(slug) as hex - the c query parameter. */
    private fun sealSlug(slug: String, host: String): String {
        val enc = cipher(Cipher.ENCRYPT_MODE, host).doFinal(slug.toByteArray(Charsets.UTF_8))
        return bytesHex(enc)
    }

    /** AES-CBC decrypt of the x-tracking payload. */
    private fun unsealPayload(payload: String, host: String): String? = try {
        val bytes = hexBytes(payload)
        String(cipher(Cipher.DECRYPT_MODE, host).doFinal(bytes), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val host = origin.substringAfter("//")
        val slug = url.trimEnd('/').substringAfterLast('/').substringBefore('?')
        if (slug.isBlank()) return
        val headers = mapOf(
            "User-Agent" to VidriftResolver.BROWSER_UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "$origin/$slug"
        )

        // 1. metadata + subtitles
        val meta = runCatching {
            JSONObject(app.get("$origin/api/stream?s=$slug&ld=1", headers = headers).text)
                .optJSONObject("data")
        }.getOrNull()
        meta?.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val subUrl = o.optString("url", "").takeIf { it.startsWith("http") } ?: continue
                val label = o.optString("label", "").takeIf { it.isNotBlank() }
                    ?: o.optString("lang", "").takeIf { it.isNotBlank() }
                    ?: "Subtitle"
                subtitleCallback(newSubtitleFile(label, subUrl))
            }
        }

        // 2. sealed stream config via the tracking call
        val c = sealSlug(slug, host)
        val tracking = runCatching {
            app.get("$origin/api/stream/tracking?c=$c&ld=1&transport=body", headers = headers)
        }.getOrNull() ?: return
        // the sealed config rides in the x-tracking response header
        // (okhttp header lookup is already case-insensitive)
        val sealed = tracking.headers["x-tracking"]?.takeIf { it.isNotBlank() } ?: return
        val json = unsealPayload(sealed, host) ?: return
        val stream = runCatching { JSONObject(json).optJSONObject("stream") }.getOrNull() ?: return

        val variants = listOfNotNull(
            stream.optString("hls", "").takeIf { it.startsWith("http") },
            stream.optString("tiktok_alt", "").takeIf { it.startsWith("http") },
            stream.optString("tiktok", "").takeIf { it.startsWith("http") }
        )
        if (variants.isEmpty()) return

        val quality = NetOutResolver.qualityFromUrl(variants.first())
        variants.forEachIndexed { i, link ->
            val label = if (i == 0) name else "$name ${i + 1}"
            callback(
                newExtractorLink(name, label, link, ExtractorLinkType.M3U8) {
                    this.quality = getQualityFromName(quality ?: label)
                    this.headers = mapOf("User-Agent" to VidriftResolver.BROWSER_UA)
                    this.referer = "$origin/"
                }
            )
        }
    }
}

class FileSunny : VSharedPlayer() {
    override var name = "FileSunny"
    override var mainUrl = "https://filesunny-play.com"
}

class TodayFiles : VSharedPlayer() {
    override var name = "TodayFiles"
    override var mainUrl = "https://todayfiles-play.com"
}

// =====================================================================================
// StreamHG - packed JWPlayer pages on rotating mirrors
// =====================================================================================

/**
 * The player picks its source as links.hls4 || links.hls3 || links.hls2 from a
 * packed JWPlayer setup; hls4 is a path relative to the embed origin while the
 * others are absolute CDN urls. The stream CDNs reject non-browser user
 * agents, so every link carries a desktop UA.
 */
open class StreamHG : ExtractorApi() {
    override var name = "StreamHG"
    override var mainUrl = "https://hanerix.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = urlOrigin(url) ?: return
        val html = runCatching {
            app.get(url, referer = referer ?: origin).text
        }.getOrNull() ?: return
        parseEmbedPage(html, origin, subtitleCallback, callback)
    }

    private suspend fun parseEmbedPage(
        html: String,
        base: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val packed = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\.split\('\|'\)\)\)""")
            .find(html)?.value
            ?: Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\}\('[\s\S]+?'\.split\('\|'\)""").find(html)?.value
            ?: return
        val unpacked = JsUnpacker(packed).unpack() ?: return

        val hls4 = Regex("""["']hls4["']\s*:\s*"([^"]+)""").find(unpacked)?.groupValues?.get(1)
        val hls3 = Regex("""["']hls3["']\s*:\s*"([^"]+)""").find(unpacked)?.groupValues?.get(1)
        val hls2 = Regex("""["']hls2["']\s*:\s*"([^"]+)""").find(unpacked)?.groupValues?.get(1)

        val m3u8 = listOfNotNull(hls4, hls3, hls2)
            .firstOrNull { it.isNotBlank() }
            ?.let {
                if (it.startsWith("http")) it
                else base.trimEnd('/') + (if (it.startsWith("/")) it else "/$it")
            }
            // fall back to any absolute stream url in the script
            ?: Regex("""(https?://[^"'\s\\]+(?:master\.txt|master\.m3u8|\.m3u8)[^"'\s\\]*)""")
                .find(unpacked)?.groupValues?.get(1)
            ?: Regex("""file\s*:\s*["'](https?://[^"']+)["']""").find(unpacked)?.groupValues?.get(1)
            ?: return

        // .vtt subtitle tracks
        val subMatches = Regex("""file\s*:\s*["'](https?://[^"']+\.vtt[^"']*)["'][^}]*?(?:label\s*:\s*["']([^"']+)["'])?""").findAll(unpacked)
        var counter = 1
        for (m in subMatches) {
            val subtitleUrl = m.groupValues[1]
            val subtitleName = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Subtitle ${counter++}"
            subtitleCallback.invoke(newSubtitleFile(subtitleName, subtitleUrl))
        }

        val labelled = Regex("""qualityLabels["']?\s*:\s*\{[^}]*?"\d+"\s*:\s*"(\d+)\s*p""", RegexOption.IGNORE_CASE)
            .find(unpacked)?.groupValues?.get(1)?.toIntOrNull()

        callback.invoke(
            newExtractorLink(name, name, m3u8, ExtractorLinkType.M3U8) {
                this.referer = base
                this.quality = labelled ?: Qualities.Unknown.value
                // the stream CDN rejects non-browser user agents
                this.headers = mapOf(
                    "User-Agent" to VidriftResolver.BROWSER_UA,
                    "Referer" to "$base/"
                )
            }
        )
    }
}

// =====================================================================================
// Vidara - /e/{code} pages with a JSON stream api
// =====================================================================================

/**
 * POST {origin}/api/stream with {"filecode": code, "device": "web", "codecs": []}
 * answers {streaming_url, title, subtitles: [{type, language, file_path}]}.
 * The stream CDN rejects non-browser user agents, so the link MUST carry a
 * desktop User-Agent header.
 */
class Vidara : ExtractorApi() {
    override var name = "Vidara"
    override var mainUrl = "https://vidara.to"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val fileCode = url.trimEnd('/').substringAfterLast('/')
        if (fileCode.isBlank()) return

        // live origin of the embed page (the api host rotates with it)
        val base = urlOrigin(url) ?: return

        val res = try {
            app.post(
                url = "$base/api/stream",
                headers = mapOf(
                    "User-Agent" to VidriftResolver.BROWSER_UA,
                    "Referer" to "$base/e/$fileCode",
                    "Content-Type" to "application/json"
                ),
                // raw JSON body - the data parameter would form-encode instead
                requestBody = "{\"filecode\":\"$fileCode\",\"device\":\"web\",\"codecs\":[]}"
                    .toRequestBody("application/json".toMediaType())
            ).text
        } catch (_: Exception) {
            null
        } ?: return

        val obj = runCatching { JSONObject(res) }.getOrNull() ?: return
        val streamUrl = obj.optString("streaming_url", "").takeIf { it.startsWith("http") } ?: return

        // caption tracks ride along in the same response
        obj.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val subUrl = o.optString("file_path", "").takeIf { it.startsWith("http") } ?: continue
                val label = o.optString("language", "").takeIf { it.isNotBlank() } ?: "Subtitle"
                subtitleCallback(newSubtitleFile(label, subUrl))
            }
        }

        val title = obj.optString("title", "")
        callback(
            newExtractorLink(source = name, name = name, url = streamUrl, type = ExtractorLinkType.M3U8) {
                this.referer = "$base/"
                this.quality = getQualityFromName(title)
                this.headers = mapOf(
                    "User-Agent" to VidriftResolver.BROWSER_UA,
                    "Referer" to "$base/"
                )
            }
        )
    }
}

// =====================================================================================
// HDPlay4U - sealed __PA_PLAY__ player
// =====================================================================================

/**
 * Every watch page embeds window.__PA_PLAY__ where the playable urls hide in a
 * sealed object k = { v: 2, s: salt, c: check, m: maxNonce, b: blob }:
 *
 * 1. Find the nonce n in [0, m] whose SHA-256(salt + n) equals the 8 words in c
 *    (client-side proof of work, m is usually 150000).
 * 2. Derive the key: SHA-256(salt + ":" + nonce + ":" + SECRET).
 * 3. Decrypt the blob: XOR every 32-byte block with SHA-256(key + bigEndian32(blockIndex)).
 *    The result is a JSON array of [path, value] pairs that patch the play object.
 * 4. The patched string values are themselves sealed with a "pa!~" prefix:
 *    base64url decode, then XOR with the site seal key.
 */
class HDPlay4U : ExtractorApi() {
    override var name = "HDPlay4u"
    override var mainUrl = "https://hdplay4u.net"
    override val requiresReferer = false

    private object Seal {
        private const val SECRET =
            "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"
        private const val SEAL_KEY = "pa4u-stream-seal-v1"
        private const val SEAL_PREFIX = "pa!~"

        class Sealed(val salt: String, val check: String, val maxNonce: Int, val blob: String)

        /**
         * Extract a balanced JSON object that starts after `marker`
         * (the first '{' following the marker). Handles braces inside strings.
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
            throw IllegalStateException("seal nonce not found")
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
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // the wrapper hands over a watch key: tt123:movie:0:0 / tt123:tv:1:2
        // movies live at /watch/{imdb}, episodes at /series/{imdb}/s-01/ep-02
        val watch = when {
            url.startsWith("http") -> url
            else -> {
                val parts = url.split(":")
                val imdb = parts.getOrNull(0)?.trim().orEmpty()
                if (imdb.isBlank()) return
                if (parts.getOrNull(1) == "tv") {
                    val s = (parts.getOrNull(2)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                    val e = (parts.getOrNull(3)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                    "$mainUrl/series/$imdb/s-${"%02d".format(s)}/ep-${"%02d".format(e)}"
                } else {
                    "$mainUrl/watch/$imdb"
                }
            }
        }
        val res = try {
            app.get(
                watch,
                headers = mapOf(
                    "User-Agent" to VidriftResolver.BROWSER_UA,
                    "Referer" to (referer ?: "https://flixhub.us/")
                )
            )
        } catch (_: Exception) {
            null
        } ?: return
        val html = res.text
        val sealed = Seal.parseK(
            Seal.extractJson(html, "window.__PA_PLAY__")?.get("k")
        ) ?: return

        // every stream variant of every version the page sealed, not just the first
        val nonce = try {
            Seal.findNonce(sealed.salt, sealed.check, sealed.maxNonce)
        } catch (_: Exception) {
            return
        }
        val entries = Seal.decrypt(sealed, nonce) ?: return

        val variants = LinkedHashMap<String, Pair<String, Boolean>>() // url -> label, isPrimary
        for (entry in entries) {
            if (!entry.isArray || entry.size() < 2) continue
            val path = entry.get(0)
            val raw = entry.get(1)?.takeIf { it.isTextual }?.asText() ?: continue
            val value = Seal.unseal(raw) ?: continue
            if (!value.startsWith("http")) continue
            val leaf = path?.takeIf { it.isArray && path.size() > 0 }?.get(path.size() - 1)?.asText() ?: continue
            val root = if (path.isArray && path.size() > 0) path.get(0).asText() else ""
            val isVideo = leaf == "video_url" || leaf == "m3u8_url" || leaf == "hls"
            if (!isVideo) continue
            val primary = root == "p" && leaf == "video_url"
            variants[value] = (name to primary)
        }
        if (variants.isEmpty()) return

        variants.entries.sortedByDescending { it.value.second }.forEach { (link, def) ->
            callback(
                newExtractorLink(source = name, name = def.first, url = link, type = ExtractorLinkType.M3U8) {
                    this.referer = "$mainUrl/"
                    this.quality = NetOutResolver.qualityFromUrl(link) ?: Qualities.Unknown.value
                    this.headers = mapOf("User-Agent" to VidriftResolver.BROWSER_UA)
                }
            )
        }
    }
}
