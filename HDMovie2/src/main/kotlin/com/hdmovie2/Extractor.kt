package com.hdmovie2

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject

// ─────────────────────────────────────────────────────────────
// HDMovie2 player infrastructure.
//
// A full scan of /movie/ pages 1..639 (15,958 detail pages) found
// these embed hosts, in order of frequency:
//
//   molop.art/watch?v=<slug>            15063   "Ultra Stream V2" JW template
//   prvs.top/?v=<slug>                  12361   AbyssPlayer (IAMCDN)
//   newhdmovie2.cz/hdm2-player/<slug>   12071   JWPlayer handshake (Ultra Stream V3)
//   short.icu/<slug>                      836   dead domain (NXDOMAIN)
//   cxhxx.com/?v=<slug>                   249   AbyssPlayer (IAMCDN)
//   player.abyssplayer.com/<slug>         240   AbyssPlayer (IAMCDN, direct)
//   it-service.lat/e/<slug>               161   ad-gate redirector
//   abyssplayer.com/<slug>                  5   AbyssPlayer (IAMCDN)
//   hdm2.biz/play?v=<slug>                 5   JWPlayer handshake (raw)
//   casthq.to/e/<slug>                     5   JS multi-hop gate
//   ok.ru / drive.google.com               6   handled by built-in extractors
//
// Hdm2Player (Ultra Stream V3 - the main playable stream)
//   The iframe 302-redirects to hdm2.biz/play?v=<slug>&auth=JWT
//   (fresh JWT per visit, ~90s validity). The hp-*.js handshake script
//   measures the live browser (innerWidth/Height, decoy spans, user
//   agent) and POSTs /api/ps.php with an HMAC-signed payload; the
//   server answers with the m3u8. The measurement only succeeds in a
//   real laid-out browser, so the page runs inside Cloudstream's
//   WebView (a real system WebView, not a headless one) and the first
//   .m3u8 request the player makes is captured.
//
// AbyssPlayer (prvs.top / cxhxx / player.abyssplayer.com - "Ultra Stream 2")
//   The page embeds `const datas = "<b64>"` with a latin-1 JSON record
//   {slug, md5_id, user_id, media, config}. media is AES-256-CTR
//   encrypted: key = md5("user_id:slug:md5_id") hex chars, counter =
//   first 16 key bytes, ciphertext = media chars truncated to byte.
//   Decrypted it holds mp4 sources (label/res_id/size) plus sealed
//   fristDatas .fd urls (first 16KB of each part AES-CTR with
//   key=md5(filename)); the plain mediastorage URL only ever exists
//   inside the player's service worker, so a WebView capture is the
//   only path that can yield a playable link. The static decrypt is
//   still used for the quality labels.
//
// Molop (Ultra Stream V2 - deprecated by the site itself)
//   scripts.php is a static JW template that plays a dead demo url and
//   shows "Ultra Stream V2 is currently unavailable" on error. Nothing
//   is emitted; the extractor exists so the link does not fall through
//   loadExtractor silently (that made the app spinner hang forever).
// ─────────────────────────────────────────────────────────────

/** site-wide browser UA, also used by the extractors */
private val UA = mapOf(
    "User-Agent" to USER_AGENT
)

/** player pages are plain templates; no cloudflare wall on the players themselves */
private fun playerHeaders(referer: String?): Map<String, String> = buildMap {
    putAll(UA)
    referer?.let { put("Referer", it) }
}

/** any media url the players request */
private val MEDIA_EXT = Regex(
    """\.(m3u8|mp4|mkv|webm|m4v|ts|mpd)(\?[^"'\s<>]*)?$""",
    RegexOption.IGNORE_CASE
)

/** hls playlists keep the extension even with long query strings */
private val M3U8_EXT = Regex("""\.m3u8(?=$|[?#])""", RegexOption.IGNORE_CASE)

/** AES helpers for the AbyssPlayer static decrypt (javax.crypto, no WebView needed) */
private object AbyssCrypto {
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
        val c = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE, cipherKey, counter)
        return c.doFinal(data)
    }

    /** media field: each char's low byte (JS charCodeAt & Uint8Array wrap) */
    fun mediaBytes(media: String): ByteArray {
        val out = ByteArray(media.length)
        for (i in media.indices) out[i] = (media[i].code and 0xFF).toByte()
        return out
    }
}

/**
 * Runs the page in the WebView and returns the first media-looking url.
 * Shared by every extractor here so behaviour (timeouts, interception)
 * stays identical across hosts.
 */
private suspend fun captureMedia(
    url: String,
    referer: String?,
    timeout: Long = 45_000L
): String? {
    val intercept = MEDIA_EXT
    val (fixed, extras) = WebViewResolver(
        interceptUrl = intercept,
        useOkhttp = false, // the handshake needs the real WebView network stack
        timeout = timeout
    ).resolveUsingWebView(url, referer = referer ?: url)

    return (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
        ?.takeIf { it.startsWith("http") }
}

// ─────────────────────────────────────────────────────────────
// Hdm2Player  (Ultra Stream V3)
// newhdmovie2.cz/hdm2-player/<slug> · hdmovie2a.biz/hdm2-player/<slug> · hdm2.biz/play?v=<slug>
// ─────────────────────────────────────────────────────────────

open class Hdm2PlayerExtractor : ExtractorApi() {
    override var name = "Hdm2Player"
    override var mainUrl = "https://newhdmovie2.cz"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // the handshake only succeeds in a real laid-out browser; the
        // WebView runs the iframe and we capture the first m3u8 JWPlayer asks for
        val link = runCatching { captureMedia(url, referer ?: "$mainUrl/") }.getOrNull()
            ?: return
        if (!M3U8_EXT.containsMatchIn(link)) return

        callback.invoke(
            newExtractorLink(name, "Ultra Stream V3", link, ExtractorLinkType.M3U8) {
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$mainUrl/"
                )
            }
        )
    }
}

/** the old mirror domain still serves the same /hdm2-player/ scheme (301s to hdmovie2.ae) */
class Hdm2PlayerAltExtractor : Hdm2PlayerExtractor() {
    override var name = "Hdm2Player"
    override var mainUrl = "https://hdmovie2a.biz"
}

/** raw hdm2.biz player urls (embeds occasionally link the play route directly) */
class Hdm2BizExtractor : Hdm2PlayerExtractor() {
    override var name = "Hdm2Player"
    override var mainUrl = "https://hdm2.biz"
}

// ─────────────────────────────────────────────────────────────
// AbyssPlayer  (Ultra Stream 2)
// prvs.top · cxhxx.com · player.abyssplayer.com · abyssplayer.com
// ─────────────────────────────────────────────────────────────

open class AbyssPlayerExtractor : ExtractorApi() {
    override var name = "AbyssPlayer"
    override var mainUrl = "https://cxhxx.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // 1) static layer: fetch the iframe page and decrypt `datas`
            //    for the quality labels (and to bail out early on dead pages)
            val labelsByRes = runCatching { decryptLabels(url, referer) }.getOrNull().orEmpty()

            // 2) playback layer: the plain mp4 only ever exists inside the
            //    player's service worker, so run the page in the WebView and
            //    capture the first media request it makes
            val link = runCatching { captureMedia(url, referer ?: "$mainUrl/") }.getOrNull()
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
            // nothing emitted; the app shows "no links" instead of hanging
        }
    }

    /** decrypts the datas payload and maps res_id -> quality label */
    private suspend fun decryptLabels(url: String, referer: String?): Map<Int, String> {
        val page = app.get(url, headers = playerHeaders(referer ?: "$mainUrl/"), timeout = 30)
        val datasB64 = Regex("""const\s+datas\s*=\s*"([^"]+)"""")
            .find(page.text)?.groupValues?.get(1) ?: return emptyMap()

        // the payload is latin-1: every byte is one char (a strict utf-8
        // decode would drop bytes and break the ciphertext)
        val jsonBytes = android.util.Base64.decode(datasB64, android.util.Base64.DEFAULT)
        val record = JSONObject(String(jsonBytes, Charsets.ISO_8859_1))

        val slug = record.optString("slug")
        val userId = record.optLong("user_id", -1L)
        val md5Id = record.optLong("md5_id", -1L)
        if (slug.isBlank() || userId <= 0 || md5Id <= 0) return emptyMap()

        val mediaObj = runCatching {
            val secret = "$userId:$slug:$md5Id"
            val plain = AbyssCrypto.decrypt(secret, AbyssCrypto.mediaBytes(record.getString("media")))
            JSONObject(String(plain, Charsets.UTF_8))
        }.getOrNull() ?: return emptyMap()

        val labels = HashMap<Int, String>()
        runCatching {
            val sources = mediaObj.optJSONObject("mp4")?.optJSONArray("sources")
            sources?.let {
                for (i in 0 until it.length()) {
                    val s = it.optJSONObject(i) ?: continue
                    s.optInt("res_id", -1).takeIf { r -> r > 0 }?.let { r ->
                        s.optString("label").takeIf { l -> l.isNotBlank() }
                            ?.let { labels.putIfAbsent(r, it) }
                    }
                }
            }
        }
        return labels
    }

    /** map the captured url back to a quality label via the res_id digit inside it */
    private fun bestLabelFor(link: String, labelsByRes: Map<Int, String>): String {
        // path shape: .../<hash>.<size>.<res_id>.fd or .../<size>.mp4
        val resId = Regex("""\.(\d+)\.(?:fd|mp4)(?:$|\?)""", RegexOption.IGNORE_CASE)
            .find(link)?.groupValues?.get(1)?.toIntOrNull()
        labelsByRes[resId]?.let { return it }
        return Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(link)?.value
            ?: link.substringAfterLast('/').substringBefore('.')
            .ifBlank { "Video" }
    }
}

/** the scan found the Abyss family spread across four hosts */
class PrvsPlayerExtractor : AbyssPlayerExtractor() {
    override var mainUrl = "https://prvs.top"
}

class AbyssDirectExtractor : AbyssPlayerExtractor() {
    override var mainUrl = "https://player.abyssplayer.com"
}

class AbyssBareExtractor : AbyssPlayerExtractor() {
    override var mainUrl = "https://abyssplayer.com"
}

// ─────────────────────────────────────────────────────────────
// Molop  (Ultra Stream V2 - deprecated by the site itself)
// scripts.php plays a dead demo url and shows an "unavailable"
// notice on error, so nothing can be emitted. The extractor still
// exists so loadExtractor never falls through silently.
// ─────────────────────────────────────────────────────────────

class MolopExtractor : ExtractorApi() {
    override var name = "MolopStream"
    override var mainUrl = "https://molop.art"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // V2 is retired: try a fast WebView capture, most pages end on
        // the "Ultra Stream V2 is currently unavailable" notice
        runCatching {
            val link = captureMedia(url, referer ?: "$mainUrl/", timeout = 30_000L) ?: return
            val label = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(link)?.value
            callback.invoke(
                newExtractorLink(name, "Ultra Stream V2", link, ExtractorLinkType.M3U8) {
                    this.quality = getQualityFromName(label)
                    this.headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to "$mainUrl/"
                    )
                }
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────
// ItService  (it-service.lat - ad-gate redirector, 161 links)
// The page is an obfuscated JS gate that window.location-replaces to
// the real player; the WebView executes it and we capture the media.
// ─────────────────────────────────────────────────────────────

open class ItServiceExtractor : ExtractorApi() {
    override var name = "ItService"
    override var mainUrl = "https://it-service.lat"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        runCatching {
            val link = captureMedia(url, referer ?: "$mainUrl/") ?: return
            val label = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(link)?.value
            val type = if (M3U8_EXT.containsMatchIn(link)) ExtractorLinkType.M3U8
            else ExtractorLinkType.VIDEO
            callback.invoke(
                newExtractorLink(name, "Stream", link, type) {
                    this.quality = getQualityFromName(label)
                    this.headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to "$mainUrl/"
                    )
                }
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────
// CastHq  (casthq.to - JS multi-hop gate, one series)
// First hop swaps in a short-lived JWT, second hop bounces through
// ww<nnn>.casthq.to with a token. All hops are plain JS, the WebView
// follows them and the media url is captured.
// ─────────────────────────────────────────────────────────────

class CastHqExtractor : ItServiceExtractor() {
    override var name = "CastHq"
    override var mainUrl = "https://casthq.to"
}
