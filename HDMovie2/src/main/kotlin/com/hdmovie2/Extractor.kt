package com.hdmovie2

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI

// ─────────────────────────────────────────────────────────────
// HDMovie2 player infrastructure.
//
// Every detail page hands out two kinds of stream buttons:
//
// Hdm2Player (newhdmovie2.cz/hdm2-player/<slug>)
//   JWPlayer page in "enforce" protection mode: the stream link is never in
//   the html. The hp-*.js handshake script (served by hdm2.biz) reads
//   data-b from script#hp-b, measures the live browser (innerWidth/Height,
//   CSS decoy spans, user agent) and only then POSTs /api/ps.php with an
//   HMAC-SHA256 signed payload; the server answers with a sealed m3u8 that
//   only JW Player's session-bound loader can open. Reproducing the
//   handshake outside a real browser is not possible (it needs layout
//   measurement), so the iframe is run in a WebView and the first
//   .m3u8 request the player makes is captured.
//
// AbyssPlayer (player.abyssplayer.com/<slug>)
//   The iframe page embeds `const datas = "<b64>"` holding a latin-1 JSON
//   record {slug, md5_id, user_id, media, config, danmu}. The media field
//   is AES-256-CTR encrypted: key = md5("user_id:slug:md5_id") hex chars
//   (32 bytes), counter = first 16 key bytes, ciphertext = media chars
//   truncated to byte each. Decrypted it holds mp4 sources with label /
//   res_id / size / path / url / partSize plus ready-to-use "fristDatas"
//   direct urls (<host>/<path>.fd). Those .fd urls are encrypted for the
//   first 16KB (AES-256-CTR, key = md5(last url segment)) and served with
//   206 range support by the sssrr.org storage; ExoPlayer cannot decrypt
//   them, so the WebView path captures the unsealed request the player
//   makes instead. The static decrypt is kept as the metadata source
//   (labels, qualities, subtitle slugs).
// ─────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
fun getBaseUrl(url: String): String = try {
    val uri = URI(url)
    "${uri.scheme}://${uri.host}"
} catch (_: Exception) {
    url
}

/** hdmovie2 player pages are plain Wordpress templates; no cloudflare wall observed */
private fun playerHeaders(referer: String): Map<String, String> = mapOf(
    "User-Agent" to USER_AGENT,
    "Referer" to referer
)

/** media url patterns captured from the live players */
private val M3U8_EXT = Regex("""\.m3u8(\?|$|#)""", RegexOption.IGNORE_CASE)
private val MEDIA_EXT = Regex(
    """\.(m3u8|mp4|mkv|webm|m4v|ts|mpd)(\?[^"'\s<>]*)?$""",
    RegexOption.IGNORE_CASE
)

/** AES helpers for the AbyssPlayer static decrypt (javax.crypto, no WebView needed) */
private object AbyssCrypto {
    private val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
    private val md5 = java.security.MessageDigest.getInstance("MD5")

    /** md5 hex of the secret, 32 lowercase chars */
    fun keyHex(secret: String): ByteArray =
        md5.digest(secret.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .toByteArray(Charsets.UTF_8)

    /** AES-256-CTR: key = 32 ascii hex chars, counter = first 16 of them */
    fun decrypt(secret: String, data: ByteArray): ByteArray {
        val keyBytes = keyHex(secret)
        val cipherKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
        val counter = javax.crypto.spec.IvParameterSpec(keyBytes.copyOfRange(0, 16))
        return cipher.init(javax.crypto.Cipher.DECRYPT_MODE, cipherKey, counter)
            .doFinal(data)
    }

    /** media field: each char's low byte (JS charCodeAt & Uint8Array wrap) */
    fun mediaBytes(media: String): ByteArray {
        val out = ByteArray(media.length)
        for (i in media.indices) out[i] = (media[i].code and 0xFF).toByte()
        return out
    }
}

// ─────────────────────────────────────────────────────────────
// Hdm2Player  (newhdmovie2.cz/hdm2-player/<slug>)
// ─────────────────────────────────────────────────────────────

class Hdm2PlayerExtractor : ExtractorApi() {
    override var name = "Hdm2Player"
    override var mainUrl = "https://newhdmovie2.cz"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // the player only starts playback through the handshake, which needs
            // a laid-out page; run the iframe in the WebView and capture the
            // first m3u8 the JWPlayer requests
            val (fixed, extras) = WebViewResolver(
                interceptUrl = M3U8_EXT,
                useOkhttp = false,
                timeout = 70_000L
            ).resolveUsingWebView(url, referer = referer ?: "$mainUrl/")

            val link = fixed?.url?.toString()
                ?: extras.firstOrNull()?.url?.toString()
                ?: return

            emit("Ultra Stream V3", link, url, callback)
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    private fun emit(server: String, link: String, referer: String, callback: (ExtractorLink) -> Unit) {
        callback.invoke(
            newExtractorLink(name, "$server · $name", link, ExtractorLinkType.M3U8) {
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to referer
                )
            }
        )
    }
}

// ─────────────────────────────────────────────────────────────
// AbyssPlayer  (player.abyssplayer.com/<slug>)
// ─────────────────────────────────────────────────────────────

class AbyssPlayerExtractor : ExtractorApi() {
    override var name = "AbyssPlayer"
    override var mainUrl = "https://player.abyssplayer.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // 1) static layer: fetch the iframe page and decrypt `datas`
            val page = app.get(url, headers = playerHeaders(referer ?: "$mainUrl/"), timeout = 30)
            val datasB64 = Regex("""const\s+datas\s*=\s*"([^"]+)"""")
                .find(page.text)?.groupValues?.get(1) ?: return

            // the payload is latin-1: every byte is one char (this is why a
            // strict utf-8 decode would drop bytes and break the ciphertext)
            val jsonBytes = java.util.Base64.getDecoder().decode(datasB64)
            val record = JSONObject(String(jsonBytes, Charsets.ISO_8859_1))

            val slug = record.optString("slug")
            val userId = record.optLong("user_id", -1L)
            val md5Id = record.optLong("md5_id", -1L)
            if (slug.isBlank() || userId <= 0 || md5Id <= 0) return

            val mediaObj = runCatching {
                val secret = "$userId:$slug:$md5Id"
                val plain = AbyssCrypto.decrypt(secret, AbyssCrypto.mediaBytes(record.getString("media")))
                JSONObject(String(plain, Charsets.UTF_8))
            }.getOrNull() ?: return

            // quality labels per res_id from the decrypted sources
            val labelsByRes = HashMap<Int, String>()
            runCatching {
                val sources = mediaObj.optJSONObject("mp4")?.optJSONArray("sources")
                sources?.let {
                    for (i in 0 until it.length()) {
                        val s = it.optJSONObject(i) ?: continue
                        s.optInt("res_id", -1).takeIf { r -> r > 0 }?.let { r ->
                            labelsByRes.putIfAbsent(r, s.optString("label"))
                        }
                    }
                }
            }

            // 2) playback layer: the .fd storage files are encrypted at rest
            //    (first 16KB AES-CTR with a per-file key), so the sealed url
            //    must be unwrapped by the player itself. Run the iframe in a
            //    WebView and capture the first media request it makes.
            val (fixed, extras) = WebViewResolver(
                interceptUrl = MEDIA_EXT,
                useOkhttp = false,
                timeout = 70_000L
            ).resolveUsingWebView(url, referer = referer ?: "$mainUrl/")

            val link = fixed?.url?.toString()
                ?: extras.firstOrNull()?.url?.toString()
                ?: return

            val label = bestLabelFor(link, labelsByRes)
            val type = if (M3U8_EXT.containsMatchIn(link)) ExtractorLinkType.M3U8
            else ExtractorLinkType.VIDEO

            callback.invoke(
                newExtractorLink(name, "Ultra Stream 2 · $label", link, type) {
                    this.quality = getQualityFromName(label)
                    this.headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to "$mainUrl/"
                    )
                }
            )
        } catch (_: Exception) {
            // nothing emitted
        }
    }

    /** map the captured url back to a quality label via the res_id digit inside it */
    private fun bestLabelFor(link: String, labelsByRes: Map<Int, String>): String {
        // path shape: .../<hash>.<size>.<res_id>.fd
        val resId = Regex("""\.(\d+)\.(?:fd|mp4)(?:$|\?)""", RegexOption.IGNORE_CASE)
            .find(link)?.groupValues?.get(1)?.toIntOrNull()
        labelsByRes[resId]?.let { return it }
        return Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(link)?.value
            ?: link.substringAfterLast('/').substringBefore('.')
            .ifBlank { "Video" }
    }
}
