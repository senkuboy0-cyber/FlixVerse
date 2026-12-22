package com.hdplay4u

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.security.MessageDigest

/**
 * HDPlay4u stream lock.
 *
 * Every page embeds `window.__PA_PLAY__` where the playable URLs are hidden in a
 * sealed object `k = { v: 2, s: salt, c: check, m: maxNonce, b: blob }`:
 *
 * 1. Find the nonce n in [0, m] whose SHA-256(salt + n) equals the 8 words in `c`.
 *    (client-side proof of work, m is usually 150000)
 * 2. Derive the key: SHA-256(salt + ":" + nonce + ":" + SECRET)
 * 3. Decrypt the blob: XOR every 32-byte block with SHA-256(key + bigEndian32(blockIndex)).
 *    The result is a JSON array of [path, value] pairs that patch the play object.
 * 4. The patched string values are themselves sealed with a "pa!~" prefix:
 *    base64url decode, then XOR with the site seal key.
 */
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
        throw IllegalStateException("HDPlay4u: seal nonce not found")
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
}
