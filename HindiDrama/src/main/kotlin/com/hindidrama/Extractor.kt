package com.hindidrama

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Extractors for hindidrama.net.
 *
 * The site embeds https://hindidrama.net/embed/tvshow_srv?search=<slug> (series
 * episodes) or /embed/movie_srv?search=<slug> (movies). That page holds a
 * `var sources = {"1": "https://...", ...}` map; the matching server buttons
 * carry the display names (Byse, Abyss, Lulu, Vidara, VidHD, VidHD2, Earn,
 * Upbolt, Vidmoly, StreamTape). Every host is handled by its own extractor:
 *
 *  - player.abyssplayer.com / absplayer.xyz  -> Abyss (const datas + enc-dec.app)
 *  - lulustream.com (redirects to live mirror)-> LuluStream (StreamHG JWPlayer unpack)
 *  - morencius.com                           -> Earnvids   (StreamHG JWPlayer unpack)
 *  - vidara.to                               -> Vidara (POST /api/stream)
 *  - vidmoly.biz / vidmoly.*                 -> Vidmoly (jwplayer file)
 *  - streamtape.com                          -> StreamTape (robotlink substring chain)
 *  - upbolt.to                               -> Upbolt (POST /dl op=embed)
 *  - bysebuho.com                            -> Byse (PoW captcha + AES-GCM playback)
 *  - vidly.pro                               -> Vidly (RSC token + encrypted /api/sources)
 *  - embed.vidrift.net                       -> Vidrift (bigbang + provider cascade)
 *
 * Everything below was verified against the live pages on 2026-12; each block
 * notes the exact page it was derived from.
 */

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** scheme + host of a url, or null when unparseable. */
internal fun urlOrigin(url: String): String? = try {
    val uri = URI(url)
    if (uri.scheme == null || uri.host == null) null else "${uri.scheme}://${uri.host}"
} catch (_: Exception) {
    null
}

/**
 * Quality from the page title / meta tags: hosts print the release name in
 * "<title>Movie 1994 720p HD ...</title>". Verified on lulustream/vidmoly pages.
 */
internal fun detectQualityFromPage(html: String): Int {
    Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)
        ?.groupValues?.get(1)
        ?.let { title ->
            Regex("""(\d{3,4})\s*p\b""", RegexOption.IGNORE_CASE).find(title)?.let {
                return getQualityFromName(it.groupValues[1] + "p")
            }
        }
    return Qualities.Unknown.value
}

// ─────────────────────────────────────────────────────────────
// hindidrama.net /embed/ page (server list)
// ─────────────────────────────────────────────────────────────

/** One server button of a hindidrama /embed/tvshow_srv|movie_srv page. */
data class HindiDramaServer(val id: String, val name: String, val url: String)

object HindiDramaEmbed {
    /**
     * Parses the embed page served at
     * https://hindidrama.net/embed/tvshow_srv?search=<slug>
     * The page holds `var sources = {"1":"https://bysebuho.com/e/x", ...}`
     * plus <button class="srv" data-id="1" title="Byse"> buttons whose
     * data-id maps into the sources object.
     */
    suspend fun servers(embedUrl: String): List<HindiDramaServer> {
        val html = app.get(embedUrl, referer = "https://hindidrama.net/").text
        val obj = Regex("""var sources = (\{[^}]+\})""").find(html)?.groupValues?.get(1)
            ?: return emptyList()
        val sources = HashMap<String, String>()
        Regex(""""([^"]+)"\s*:\s*"([^"]+)"""").findAll(obj).forEach {
            sources[it.groupValues[1]] = it.groupValues[2]
        }
        val titles = HashMap<String, String>()
        Regex("""<button[^>]*class="srv[^"]*"[^>]*data-id="([^"]+)"[^>]*title="([^"]+)"""")
            .findAll(html).forEach { titles[it.groupValues[1]] = it.groupValues[2] }
        return sources.entries
            .sortedBy { it.key.toIntOrNull() ?: 999 }
            .mapNotNull { (id, url) ->
                if (!url.startsWith("http")) null
                else HindiDramaServer(id, titles[id] ?: id, url)
            }
    }
}

// ─────────────────────────────────────────────────────────────
// StreamHG family: LuluStream + Earnvids
// Verified on:
//   https://lulustream.com/e/7dudalmhfib2    (packed jwplayer, master.m3u8)
//   https://morencius.com/embed/ik2af8d0x8uw (packed hls4 + vtt tracks)
// ─────────────────────────────────────────────────────────────

open class StreamHg : ExtractorApi() {
    override var name = "StreamHG"
    override var mainUrl = "https://hgcloud.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // live origin of the embed page (this family rotates domains)
        val origin = urlOrigin(url) ?: mainUrl
        val path = try {
            URI(url).rawPath?.takeIf { it.isNotBlank() } ?: "/e/${url.substringAfterLast('/')}"
        } catch (_: Exception) {
            "/e/${url.substringAfterLast('/')}"
        }

        var html = app.get(url, referer = referer ?: origin).text
        var base = origin

        // Loading shell -> follow the site's own domain rotation
        if (!html.contains("p,a,c,k,e,d") && html.contains("main.js")) {
            val resolved = resolveLiveEmbed(origin, path) ?: return
            base = resolved.first
            html = resolved.second
        }

        parseEmbedPage(html, base, subtitleCallback, callback)
    }

    /**
     * Parses the packed JWPlayer setup of an embed page. The player picks
     * its source as links.hls4 || links.hls3 || links.hls2 (hls4 can be a
     * path relative to the embed origin; absolute CDN urls are kept as-is),
     * with a plain `sources:[{file:"https://..."}]` fallback.
     */
    private suspend fun parseEmbedPage(
        html: String,
        base: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val packed = Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?\.split\('\|'\)\)\)""")
            .find(html)?.value
            ?: Regex("""eval\(function\(p,a,c,k,e,d\)[\s\S]+?'\.split\('\|'\)""").find(html)?.value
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

        // subtitles .vtt
        val subMatches = Regex("""file\s*:\s*["'](https?://[^"']+\.vtt[^"']*)["'][^}]*?(?:label\s*:\s*["']([^"']+)["'])?""")
            .findAll(unpacked)
        var counter = 1
        for (m in subMatches) {
            val subtitleUrl = m.groupValues[1]
            val subtitleName = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Subtitle ${counter++}"
            subtitleCallback.invoke(SubtitleFile(subtitleName, subtitleUrl))
        }

        val labelled = Regex("""qualityLabels["']?\s*:\s*\{[^}]*?"\d+"\s*:\s*"(\d+)\s*p""", RegexOption.IGNORE_CASE)
            .find(unpacked)?.groupValues?.get(1)?.toIntOrNull()

        callback.invoke(
            newExtractorLink(name, name, m3u8, ExtractorLinkType.M3U8) {
                this.referer = base
                this.quality = labelled ?: detectQualityFromPage(html)
                // the stream CDN rejects non-browser user agents (403)
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$base/"
                )
            }
        )
    }

    /**
     * Reads the current mirror pool from the shell page's /main.js and
     * returns the first mirror that serves a real embed page for [path].
     */
    private suspend fun resolveLiveEmbed(origin: String, path: String): Pair<String, String>? {
        val js = runCatching {
            app.get("$origin/main.js", referer = "$origin/").text
        }.getOrNull() ?: return null

        for (mirror in streamHgMirrorCandidates(js)) {
            if (mirror.equals(origin.substringAfter("//"), true)) continue
            val mirrorUrl = "https://$mirror$path"
            val page = runCatching {
                app.get(mirrorUrl, referer = "$origin/").text
            }.getOrNull() ?: continue
            if (page.contains("p,a,c,k,e,d")) return "https://$mirror" to page
        }
        return null
    }

    /** Mirror domain candidates decoded from the obfuscated /main.js table. */
    private fun streamHgMirrorCandidates(js: String): List<String> {
        return runCatching {
            val entries = obfStringArray(js) ?: return emptyList()
            val decoder = obfDecoderName(js) ?: return emptyList()
            val wrappers = obfWrappers(js, decoder)
            if (wrappers.isEmpty()) return emptyList()

            val offset = obfIndexOffset(js, decoder)
            val rotation = obfRotation(js) ?: return emptyList()
            val shift = obfRotationShift(entries, rotation, wrappers, offset) ?: return emptyList()

            // decode every wrapper call in source order and keep the longest
            // run of domain-part fragments
            val callRe = Regex("""(_0x[0-9a-f]+)\(((?:[^()'"]|'[^']*')*)\)""")
            val fragRe = Regex("""^[a-z0-9][a-z0-9.\-]{1,13}$""")

            var best = listOf<String>()
            var cur = mutableListOf<String>()
            for (m in callRe.findAll(js)) {
                val w = wrappers[m.groupValues[1]] ?: continue
                val args = argTokens(m.groupValues[2])
                val idxTok = args.getOrNull(w.first)?.trim() ?: continue
                val keyTok = args.getOrNull(w.second)?.trim()?.trim('\'') ?: continue
                val idx = hexArg(idxTok) ?: continue
                val value = obfDecode(entries, idx - w.third, keyTok, offset, shift) ?: continue
                if (fragRe.matches(value)) {
                    cur.add(value)
                    if (cur.size > best.size) best = cur.toList()
                } else {
                    cur = mutableListOf()
                }
            }

            // join consecutive fragments into every domain-shaped candidate
            val domRe = Regex("""^(?=.{4,40}$)[a-z0-9-]+(\.[a-z0-9-]+)*\.[a-z]{2,6}$""")
            val found = LinkedHashSet<String>()
            for (i in best.indices) {
                var acc = ""
                for (j in i until minOf(best.size, i + 6)) {
                    acc += best[j]
                    if (acc.length > 40) break
                    if (domRe.matches(acc)) found.add(acc)
                }
            }
            // short candidates first: real mirrors beat accidental joins
            found.sortedBy { it.length }.take(12)
        }.getOrDefault(emptyList())
    }

    /** Hex literal of the obfuscator calls: "0x1b3" / "-0x3a". */
    private fun hexArg(tok: String): Int? {
        val t = tok.trim().lowercase()
        val negative = t.startsWith("-")
        val hex = (if (negative) t.drop(1) else t).removePrefix("0x")
        if (hex.isEmpty() || hex.any { it !in "0123456789abcdef" }) return null
        val value = hex.toLongOrNull(16) ?: return null
        return (if (negative) -value else value).toInt()
    }

    /** The giant string-array literal of the obfuscator output. */
    private fun obfStringArray(js: String): List<String>? {
        val startRe = Regex("""function\s+_0x[0-9a-f]+\s*\(\s*\)\s*\{\s*(?:const|var|let)\s+_0x[0-9a-f]+\s*=\s*\[""")
        val m = startRe.find(js) ?: return null
        val open = m.range.last
        // the array itself may contain ']' inside string literals, so scan
        // for the first unquoted closing bracket instead of indexOf
        var inStr: Char? = null
        var close = -1
        var i = open + 1
        while (i < js.length) {
            val c = js[i]
            val cur = inStr
            if (cur != null) {
                if (c == '\\') { i += 2; continue }
                if (c == cur) inStr = null
            } else when (c) {
                '\'', '"' -> inStr = c
                ']' -> { close = i; break }
            }
            i++
        }
        if (close < 0 || close - open < 500) return null
        val body = js.substring(open + 1, close)
        val out = mutableListOf<String>()
        val litRe = Regex("""'((?:[^'\\]|\\.)*)'""")
        var idx = 0
        while (true) {
            val lm = litRe.find(body, idx) ?: break
            idx = lm.range.last + 1
            out.add(unescapeJs(lm.groupValues[1]))
        }
        return if (out.size > 50) out else null
    }

    private fun unescapeJs(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'x' -> {
                        val hex = s.drop(i + 2).take(2)
                        hex.toIntOrNull(16)?.let { sb.append(it.toChar()); i += 3 } ?: sb.append(c)
                    }
                    'u' -> {
                        val hex = s.drop(i + 2).take(4)
                        hex.toIntOrNull(16)?.let { sb.append(it.toChar()); i += 5 } ?: sb.append(c)
                    }
                    else -> { sb.append(s[i + 1]); i += 1 }
                }
                i += 1
            } else {
                sb.append(c)
                i += 1
            }
        }
        return sb.toString()
    }

    /** Name of the RC4/base64 decoder function (calls the array function). */
    private fun obfDecoderName(js: String): String? {
        val decRe = Regex("""function\s+(_0x[0-9a-f]+)\s*\(\s*_0x[0-9a-f]+\s*,\s*_0x[0-9a-f]+\s*\)\s*\{""")
        for (m in decRe.findAll(js)) {
            val open = m.range.last
            val close = matchBrace(js, open) ?: continue
            val body = js.substring(m.range.first, close)
            if (body.length in 101..9000 && Regex("""_0x[0-9a-f]+\(\)""").containsMatchIn(body)) {
                return m.groupValues[1]
            }
        }
        return null
    }

    /** Small arg shuffling wrappers around the decoder: (idxArgIdx, keyArgIdx, offset). */
    private fun obfWrappers(js: String, decoder: String): Map<String, Triple<Int, Int, Int>> {
        val re = Regex(
            """function\s+(_0x[0-9a-f]+)\s*\(([^)]*)\)\s*\{\s*return\s+$decoder\s*\(\s*(_0x[0-9a-f]+)\s*(?:-\s*(-?0x[0-9a-fA-F]+))?\s*,\s*(_0x[0-9a-f]+)\s*\)\s*;?\s*\}"""
        )
        val out = mutableMapOf<String, Triple<Int, Int, Int>>()
        for (m in re.findAll(js)) {
            val offStr = m.groupValues[4].takeIf { it.isNotBlank() } ?: continue
            val argNames = m.groupValues[2].split(',').map { it.trim() }
            val magnitude = offStr.drop(1).toLongOrNull(16) ?: continue
            val off = if (offStr.startsWith("-")) -magnitude else magnitude
            val idxArg = argNames.indexOf(m.groupValues[3])
            val keyArg = argNames.indexOf(m.groupValues[5])
            if (idxArg >= 0 && keyArg >= 0) out[m.groupValues[1]] = Triple(idxArg, keyArg, off.toInt())
        }
        return out
    }

    /** Constant subtracted from every raw index inside the decoder. */
    private fun obfIndexOffset(js: String, decoder: String): Int {
        val start = js.indexOf("function $decoder")
        if (start < 0) return 0
        val m = Regex("""_0x[0-9a-f]+\s*=\s*_0x[0-9a-f]+\s*-\s*\(([^;]+)\);""").find(js, start) ?: return 0
        return evalArith(m.groupValues[1])?.toInt() ?: 0
    }

    /** The leading rotation IIFE: (target, check expression). */
    private fun obfRotation(js: String): Pair<Long, String>? {
        val close = matchParen(js, 0) ?: return null
        val rot = js.substring(0, close)
        val tgt = Regex("""\}\s*\(\s*_0x[0-9a-f]+\s*,\s*(.*)\)\s*\)\s*;?\s*$""").find(rot)?.groupValues?.get(1) ?: return null
        val chk = Regex("""try\{const _0x[0-9a-f]+=([\s\S]*?);if\(_0x[0-9a-f]+===_0x[0-9a-f]+\)break""").find(rot)?.groupValues?.get(1) ?: return null
        val target = evalArith(tgt) ?: return null
        return target to chk
    }

    /**
     * Replays the rotation loop: shifts the array until the checksum of the
     * check expression equals the target, then returns the shift count.
     */
    private fun obfRotationShift(
        entries: List<String>,
        rotation: Pair<Long, String>,
        wrappers: Map<String, Triple<Int, Int, Int>>,
        offset: Int
    ): Int? {
        val (target, chk) = rotation
        val callRe = Regex("""(_0x[0-9a-f]+)\(((?:[^()'"]|'[^']*')*)\)""")
        data class Call(val full: String, val idx: Int, val key: String)
        val calls = mutableListOf<Call>()
        for (m in callRe.findAll(chk)) {
            val w = wrappers[m.groupValues[1]] ?: continue
            val args = argTokens(m.groupValues[2])
            val idxTok = args.getOrNull(w.first)?.trim() ?: continue
            val keyTok = args.getOrNull(w.second)?.trim()?.trim('\'') ?: continue
            val idx = hexArg(idxTok) ?: continue
            calls.add(Call(m.groupValues[0], idx - w.third, keyTok))
        }
        if (calls.isEmpty()) return null
        val n = entries.size
        for (s in 0 until n) {
            var expr = chk
            for (c in calls) {
                val v = obfDecode(entries, c.idx, c.key, offset, s)
                val parsed = v?.trim()?.toLongOrNull()
                expr = expr.replace(c.full, parsed?.toString() ?: "NaN")
            }
            expr = expr.replace(Regex("""parseInt\(NaN\)"""), "NaN")
                .replace(Regex("""parseInt\((-?\d+)\)"""), "$1")
            val value = evalArith(expr) ?: continue
            if (value == target) return s
        }
        return null
    }

    /** "https" style decode: array entry -> base64 -> utf8 -> RC4 over char codes. */
    private fun obfDecode(entries: List<String>, rawIdx: Int, key: String, offset: Int, shift: Int): String? {
        val n = entries.size
        if (n == 0) return null
        val pos = ((rawIdx - offset + shift) % n + n) % n
        val entry = entries.getOrNull(pos) ?: return null
        val bytes = obfBase64(entry) ?: return null
        val decoded = String(bytes, Charsets.UTF_8)
        if (decoded.isEmpty() || key.isEmpty()) return null

        // RC4 keystream over the decoded string's char codes
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + key[i % key.length].code) % 256
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        var i = 0
        j = 0
        val out = StringBuilder(decoded.length)
        for (ch in decoded) {
            i = (i + 1) % 256
            j = (j + s[i]) % 256
            val t = s[i]; s[i] = s[j]; s[j] = t
            out.append(((ch.code xor s[(s[i] + s[j]) % 256]) and 0xFFFF).toChar())
        }
        return out.toString()
    }

    /** Base64 with the obfuscator's lowercase-first alphabet. */
    private fun obfBase64(input: String): ByteArray? {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+/="
        var acc = 0
        var bits = 0
        val out = ArrayList<Byte>(input.length * 3 / 4)
        for (c in input) {
            val idx = alphabet.indexOf(c)
            if (idx < 0 || idx == 64) continue
            acc = (acc shl 6) or idx
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((acc shr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    /** Tiny arithmetic evaluator for the obfuscator's hex math (ints, + - * /). */
    private fun evalArith(expr: String): Long? = ArithParser(expr).parse()

    /**
     * Recursive-descent parser as a small class so that primary/term/sum can
     * call each other (local functions in Kotlin cannot be mutually recursive).
     */
    private class ArithParser(private val expr: String) {
        private var pos = 0

        fun parse(): Long? {
            val result = sum() ?: return null
            skipWs()
            if (pos != expr.length) return null
            return if (result.isNaN() || result.isInfinite()) null else result.toLong()
        }

        private fun skipWs() { while (pos < expr.length && expr[pos].isWhitespace()) pos++ }

        private fun primary(): Double? {
            skipWs()
            if (pos < expr.length && expr[pos] == '(') {
                pos++
                val v = sum() ?: return null
                skipWs()
                if (pos < expr.length && expr[pos] == ')') pos++
                return v
            }
            var sign = 1.0
            skipWs()
            while (pos < expr.length && expr[pos] == '+') { pos++; skipWs() }
            while (pos < expr.length && expr[pos] == '-') { sign = -sign; pos++; skipWs() }
            val rest = expr.substring(pos)
            val m = Regex("""^0[xX][0-9a-fA-F]+|^\d+""").find(rest) ?: return null
            pos += m.value.length
            val value = if (m.value.startsWith("0x") || m.value.startsWith("0X"))
                m.value.substring(2).toLongOrNull(16)?.toDouble() else m.value.toDoubleOrNull()
            return value?.times(sign)
        }

        private fun term(): Double? {
            var v = primary() ?: return null
            while (true) {
                skipWs()
                if (pos < expr.length && expr[pos] == '*') { pos++; v *= primary() ?: return null }
                else if (pos + 1 < expr.length && expr[pos] == '/' && expr[pos + 1] != '/') {
                    pos++
                    v /= primary() ?: return null
                } else return v
            }
        }

        private fun sum(): Double? {
            var v = term() ?: return null
            while (true) {
                skipWs()
                if (pos < expr.length && expr[pos] == '+') { pos++; v += term() ?: return null }
                else if (pos < expr.length && expr[pos] == '-') { pos++; v -= term() ?: return null }
                else return v
            }
        }
    }

    private fun matchBrace(js: String, open: Int): Int? {
        var depth = 0
        var inStr: Char? = null
        var i = open
        while (i < js.length) {
            val c = js[i]
            val cur = inStr
            if (cur != null) {
                if (c == '\\') { i += 2; continue }
                if (c == cur) inStr = null
            } else when (c) {
                '\'', '"' -> inStr = c
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i + 1 }
            }
            i++
        }
        return null
    }

    private fun matchParen(js: String, open: Int): Int? {
        var depth = 0
        var inStr: Char? = null
        var i = open
        while (i < js.length) {
            val c = js[i]
            val cur = inStr
            if (cur != null) {
                if (c == '\\') { i += 2; continue }
                if (c == cur) inStr = null
            } else when (c) {
                '\'', '"' -> inStr = c
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return i + 1 }
            }
            i++
        }
        return null
    }

    private fun argTokens(args: String): List<String> =
        Regex("""'(?:[^'\\]|\\.)*'|[^,]+""").findAll(args).map { it.value }.toList()
}

/** lulustream.com/e/{code} - JWPlayer unpack family (redirects to a live mirror like luplaylu.com). */
class LuluStream : StreamHg() {
    override var name = "LuluStream"
    override var mainUrl = "https://lulustream.com"
}

/** morencius.com/embed/{code} - the "Earn" server, same JWPlayer unpack family. */
class Earnvids : StreamHg() {
    override var name = "Earnvids"
    override var mainUrl = "https://morencius.com"
}

// ─────────────────────────────────────────────────────────────
// Abyss: player.abyssplayer.com/{code} + absplayer.xyz/?v={code}
// Verified on https://player.abyssplayer.com/O-3pJ8GK_D:
//   const datas = "<b64>" -> POST enc-dec.app/api/dec-abyss -> sources[]
// (absplayer.xyz additionally domain-locks the embed; it returns the same
//  "Invalid embedded domain name" page for every plain referer tried, so it
//  simply yields nothing there.)
// ─────────────────────────────────────────────────────────────

class Abyss : ExtractorApi() {
    override var name = "Abyss"
    override var mainUrl = "https://abyssplayer.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Origin" to "https://playhydrax.com",
            "Referer" to "https://playhydrax.com/"
        )

        val document = app.get(url, headers = headers).document
        val scripts = document.select("script").joinToString("\n") { it.data() }

        val encrypted = Regex("""const\s+datas\s*=\s*"([^"]*)"""")
            .find(scripts)?.groupValues?.getOrNull(1) ?: return

        val decrypted = app.post(
            url = "https://enc-dec.app/api/dec-abyss",
            headers = headers,
            requestBody = """{"text":"$encrypted"}""".toRequestBody("application/json".toMediaType())
        ).parsedSafe<AbyssResponse>()?.result ?: return

        decrypted.sources
            .filter { it.status }
            .forEach { source ->
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name [${source.codec.uppercase()}]",
                        url = source.url,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = getQualityFromName(source.type)
                        this.headers = mapOf("Referer" to "https://playhydrax.com/")
                    }
                )
            }
    }

    data class AbyssResponse(val status: Long, val result: Result)
    data class Result(val sources: List<AbyssSource>)
    data class AbyssSource(
        val url: String,
        val size: Long,
        val type: String,
        val codec: String,
        val status: Boolean,
    )
}

// ─────────────────────────────────────────────────────────────
// Vidara: vidara.to/e/{code}
// Verified on https://vidara.to/e/MDzeyR3ghrAj:
//   POST https://vidara.to/api/stream {"filecode","device":"web","codecs":[]}
//   -> { streaming_url (m3u8), subtitles[] }
// ─────────────────────────────────────────────────────────────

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

        val res = runCatching {
            app.post(
                url = "$base/api/stream",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$base/e/$fileCode",
                    "Content-Type" to "application/json"
                ),
                requestBody = """{"filecode":"$fileCode","device":"web","codecs":[]}"""
                    .toRequestBody("application/json".toMediaType())
            ).parsedSafe<VidaraResponse>()
        }.getOrNull() ?: return

        val streamUrl = res.streaming_url?.takeIf { it.startsWith("http") } ?: return

        res.subtitles.orEmpty().forEach { sub ->
            val subUrl = sub.file_path?.takeIf { it.startsWith("http") } ?: return@forEach
            subtitleCallback(SubtitleFile(sub.language?.takeIf { it.isNotBlank() } ?: "Subtitle", subUrl))
        }

        callback(
            newExtractorLink(source = name, name = name, url = streamUrl, type = ExtractorLinkType.M3U8) {
                this.referer = "$base/"
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$base/"
                )
            }
        )
    }

    data class VidaraResponse(
        val streaming_url: String? = null,
        val title: String? = null,
        val subtitles: List<VidaraSubtitle>? = null,
        val default_sub_lang: String? = null
    )

    data class VidaraSubtitle(
        val type: Int? = null,
        val language: String? = null,
        val file_path: String? = null
    )
}

// ─────────────────────────────────────────────────────────────
// Vidmoly: vidmoly.biz/embed-{code}.html (any vidmoly.* mirror)
// Verified on https://vidmoly.biz/embed-nagkvbwvzaxa.html:
//   jwplayer().setup({sources:[{file:"https://.../master.m3u8?t=..."}]})
// ─────────────────────────────────────────────────────────────

class Vidmoly : ExtractorApi() {
    override var name = "Vidmoly"
    override var mainUrl = "https://vidmoly.biz"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val base = urlOrigin(url) ?: mainUrl
        val txt = app.get(url, referer = referer ?: base).text

        val m3u8 = Regex("""file\s*:\s*['"]([^'"]+\.m3u8[^'"]*)['"]""")
            .find(txt)?.groupValues?.get(1)
            ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(txt)?.value
            ?: return

        Regex("""file\s*:\s*['"](https[^'"]+\.vtt[^'"]*)['"][\s\S]{0,200}?label\s*:\s*['"]([^'"]*)['"]""")
            .find(txt)?.let { match ->
                subtitleCallback(SubtitleFile(match.groupValues[2].ifBlank { "English" }, match.groupValues[1]))
            }

        callback(
            newExtractorLink(name, name, url = m3u8, type = ExtractorLinkType.M3U8) {
                this.referer = base
                this.quality = detectQualityFromPage(txt)
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$base/"
                )
            }
        )
    }
}

// ─────────────────────────────────────────────────────────────
// StreamTape: streamtape.com/e/{code}
// Verified on https://streamtape.com/e/dQoP0xOBjWfk8pZ:
//   document.getElementById('robotlink').innerHTML =
//     '//streamtape.s' + ('xcdite/get_video?id=...').substring(2).substring(1)
// ─────────────────────────────────────────────────────────────

class StreamTape : ExtractorApi() {
    override var name = "StreamTape"
    override var mainUrl = "https://streamtape.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = app.get(url, referer = referer ?: mainUrl).text

        val match = Regex(
            """getElementById\(['"]robotlink['"]\)\.innerHTML\s*=\s*'([^']*)'\s*((?:\.substring\(\d+\))*)\s*\+\s*\('([^']*)'\)\s*((?:\.substring\(\d+\))*)"""
        ).find(html) ?: return

        var part1 = match.groupValues[1]
        Regex("""\.substring\((\d+)\)""").findAll(match.groupValues[2]).forEach {
            part1 = part1.substring(it.groupValues[1].toInt())
        }

        var part2 = match.groupValues[3]
        Regex("""\.substring\((\d+)\)""").findAll(match.groupValues[4]).forEach {
            part2 = part2.substring(it.groupValues[1].toInt())
        }

        val finalUrl = "https:$part1$part2"
        if (!finalUrl.contains("get_video")) return

        callback(
            newExtractorLink(name, name, url = finalUrl, type = ExtractorLinkType.VIDEO) {
                this.referer = urlOrigin(url) ?: mainUrl
                this.quality = detectQualityFromPage(html)
                this.headers = mapOf("User-Agent" to USER_AGENT)
            }
        )
    }
}

// ─────────────────────────────────────────────────────────────
// Upbolt: upbolt.to/e/{code}
// Verified on https://upbolt.to/e/jjlynaxr0rbf:
//   the /e/ page posts op=embed&file_code&auto=1&referer to /dl; the
//   response carries jwplayer().setup({sources:[{file:".../master.m3u8?..."}]})
// ─────────────────────────────────────────────────────────────

class Upbolt : ExtractorApi() {
    override var name = "Upbolt"
    override var mainUrl = "https://upbolt.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val base = urlOrigin(url) ?: mainUrl
        val code = url.trimEnd('/').substringAfterLast('/')
            .removeSuffix(".html").substringAfter("-")

        val html = app.post(
            url = "$base/dl",
            data = mapOf(
                "op" to "embed",
                "file_code" to code,
                "auto" to "1",
                "referer" to (referer ?: "https://hindidrama.net/")
            ),
            referer = url
        ).text

        val m3u8 = Regex("""file\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""")
            .find(html)?.groupValues?.get(1)
            ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(html)?.value
            ?: return

        // real caption tracks only; _sli.vtt is the seekbar preview
        Regex("""file\s*:\s*["'](https?://[^"']+\.vtt[^"']*)["']""")
            .findAll(html)
            .filterNot { it.groupValues[1].contains("_sli") }
            .forEach { subtitleCallback(SubtitleFile("English", it.groupValues[1])) }

        callback(
            newExtractorLink(name, name, url = m3u8, type = ExtractorLinkType.M3U8) {
                this.referer = base
                this.quality = detectQualityFromPage(html)
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$base/"
                )
            }
        )
    }
}

// ─────────────────────────────────────────────────────────────
// Byse: bysebuho.com/e/{code}
//
// The React/Vite embed player talks to its own API on the same origin:
//   GET  /api/videos/{code}/embed/settings   -> player config (embed headers accepted)
//   POST /api/videos/{code}/embed/captcha    -> {pow_nonce, pow_difficulty, pow_token}
//   POST /api/videos/{code}/embed/captcha/verify {pow_token, solution} -> {token}
//   GET  /api/videos/{code}/embed/playback   -> {playback{version,key_parts,iv,payload},
//                                                sources, tracks}
// The PoW solution is the smallest i with leadingZeroBits(hash(nonce+":"+i)) >=
// difficulty; the custom hash is ported 1:1 from the site's pow bundle
// (verified: a Python port of the algorithm round-trips through the real JS).
// playback is AES-256-GCM: key = key_parts[v-1] + key_parts[31-v] (same scheme
// the bysetayico.com API shipped).
// NOTE: the captcha/playback endpoints are additionally behind a device
// attestation that blocks datacenter clients; on those networks this extractor
// simply emits nothing and the other servers still work.
// ─────────────────────────────────────────────────────────────

class Byse : ExtractorApi() {
    override var name = "Byse"
    override var mainUrl = "https://bysebuho.com"
    override val requiresReferer = true

    /** the site's custom stream hash (ChaCha-like mixing), from pow-AYbW7JLN.js */
    private fun hash(bytes: ByteArray): IntArray {
        fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))
        fun ee(t: IntArray) {
            t[0] = t[0] + t[1]
            t[3] = rotl(t[3] xor t[0], 16)
            t[2] = t[2] + t[3]
            t[1] = rotl(t[1] xor t[2], 12)
            t[0] = t[0] + t[1]
            t[3] = rotl(t[3] xor t[0], 8)
            t[2] = t[2] + t[3]
            t[1] = rotl(t[1] xor t[2], 7)
        }
        val t = intArrayOf(1779033703, 3144134277.toInt(), 1013904242, 2773480762.toInt())
        for (b in bytes) {
            t[0] = t[0] + b.toInt()
            t[0] = rotl(t[0], 7)
            ee(t)
        }
        repeat(8) { ee(t) }
        val se = 512
        val et = se - 1
        val r = IntArray(se)
        for (s in 0 until se) {
            ee(t)
            r[s] = t[0] xor t[2]
        }
        repeat(2) {
            for (i in 0 until se) {
                val c = r[i] and et
                var a = r[i] + r[c]
                a = rotl(a, 13)
                a = a xor (r[(i + 1) and et] * -1640531527)
                r[i] = a
                t[0] = t[0] xor a
                ee(t)
            }
        }
        val out = IntArray(8)
        val o = se / 8
        for (s in 0 until 8) {
            ee(t)
            var i = t[0]
            val c = s * o
            for (a in 0 until o) {
                val l = r[c + a]
                i += l
                i = rotl(i, 5)
                i = i xor (l * -2049366397)
            }
            out[s] = i xor t[2]
        }
        return out
    }

    private fun leadingZeroBits(words: IntArray): Int {
        var total = 0
        for (w in words) {
            if (w == 0) { total += 32; continue }
            return total + Integer.numberOfLeadingZeros(w)
        }
        return total
    }

    private fun solvePow(nonce: String, difficulty: Int, deadline: Long): String? {
        if (difficulty <= 0) return "0"
        val prefix = (nonce + ":").toByteArray(Charsets.ISO_8859_1)
        var i = 0
        while (System.currentTimeMillis() < deadline) {
            repeat(1024) {
                val input = prefix + i.toString().toByteArray(Charsets.ISO_8859_1)
                if (leadingZeroBits(hash(input)) >= difficulty) return i.toString()
                i++
            }
        }
        return null
    }

    private fun b64UrlDecode(s: String): ByteArray {
        var t = s.replace('-', '+').replace('_', '/')
        t += "=".repeat((4 - t.length % 4) % 4)
        return Base64.decode(t, Base64.DEFAULT)
    }

    /** AES-256-GCM decrypt of the playback object (same as the bysetayico API). */
    private fun decryptPlayback(playback: JSONObject): JSONObject {
        val v = playback.optString("version").trim().toIntOrNull()
            ?: throw IllegalArgumentException("bad version")
        val keyPartsArr = playback.optJSONArray("key_parts")
            ?: throw IllegalArgumentException("missing key_parts")
        val keyParts = (0 until keyPartsArr.length()).map { keyPartsArr.optString(it) }
        val i1 = v
        val i2 = 31 - v
        if (i1 < 1 || i2 < 1 || i1 > keyParts.size || i2 > keyParts.size) {
            throw IllegalArgumentException("version out of range")
        }
        val key = b64UrlDecode(keyParts[i1 - 1]) + b64UrlDecode(keyParts[i2 - 1])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, b64UrlDecode(playback.optString("iv"))))
        return JSONObject(String(cipher.doFinal(b64UrlDecode(playback.optString("payload"))), Charsets.UTF_8))
    }

    private fun emitTracks(tracks: org.json.JSONArray?, subtitleCallback: (SubtitleFile) -> Unit) {
        if (tracks == null) return
        for (i in 0 until tracks.length()) {
            val t = tracks.optJSONObject(i) ?: continue
            val subUrl = t.optString("url").ifBlank { t.optString("file") }.ifBlank { t.optString("src") }
            if (!subUrl.startsWith("http")) continue
            val lang = t.optString("label").ifBlank { t.optString("language") }.ifBlank { t.optString("lang") }.ifBlank { "Unknown" }
            subtitleCallback(SubtitleFile(lang, subUrl))
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val base = urlOrigin(url) ?: mainUrl
        val code = Regex("""/e/([A-Za-z0-9]+)""").find(url)?.groupValues?.getOrNull(1)
            ?: url.trimEnd('/').substringAfterLast('/').substringBefore('?')
        if (code.isBlank()) return

        val headers = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json",
            "Origin" to base,
            "Referer" to url,
            "X-Embed-Origin" to "hindidrama.net"
        )

        // 1. settings (also tells whether the player check is on)
        val settings = runCatching {
            val res = app.get("$base/api/videos/$code/embed/settings", headers = headers)
            if (!res.isSuccessful) return
            JSONObject(res.text)
        }.getOrNull() ?: return

        // 2-4. player check (PoW) -> token
        var captchaToken: String? = null
        if (settings.optBoolean("captcha_required", true)) {
            val challenge = runCatching {
                val res = app.post("$base/api/videos/$code/embed/captcha", headers = headers,
                    requestBody = "{}".toRequestBody("application/json".toMediaType()))
                if (!res.isSuccessful) return
                JSONObject(res.text)
            }.getOrNull() ?: return

            val nonce = challenge.optString("pow_nonce")
            val difficulty = challenge.optInt("pow_difficulty", 0)
            val powToken = challenge.optString("pow_token")
            val expires = challenge.optLong("expires_in", 20)
            val solution = solvePow(nonce, difficulty, System.currentTimeMillis() + (expires - 3).coerceIn(4, 20) * 1000L)
                ?: return

            captchaToken = runCatching {
                val res = app.post(
                    "$base/api/videos/$code/embed/captcha/verify",
                    headers = headers + mapOf("Content-Type" to "application/json"),
                    requestBody = JSONObject()
                        .put("pow_token", powToken)
                        .put("solution", solution)
                        .toString()
                        .toRequestBody("application/json".toMediaType())
                ).text
                val obj = JSONObject(res)
                if (obj.optString("status") == "ok") obj.optString("token").takeIf { it.isNotBlank() } else null
            }.getOrNull() ?: return
        }

        // 5. playback
        val playHeaders = if (captchaToken != null) headers + mapOf("X-Captcha-Token" to captchaToken) else headers
        val playbackText = runCatching {
            val res = app.get("$base/api/videos/$code/embed/playback", headers = playHeaders)
            if (!res.isSuccessful) return
            res.text
        }.getOrNull() ?: return

        val root = runCatching { JSONObject(playbackText) }.getOrNull() ?: return
        emitTracks(root.optJSONArray("tracks"), subtitleCallback)

        val decrypted = runCatching { decryptPlayback(root.optJSONObject("playback") ?: return) }
            .getOrNull() ?: return

        val sources = decrypted.optJSONArray("sources") ?: return
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val streamUrl = src.optString("url").takeIf { it.startsWith("http") } ?: continue
            val label = src.optString("label").ifBlank { src.optString("quality") }.ifBlank { "Unknown" }
            val mime = src.optString("mime_type")
            val isHls = mime.contains("mpegurl", true) || streamUrl.contains(".m3u8", true)
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = getQualityFromName(label)
                    this.referer = base
                    this.headers = mapOf(
                        "Referer" to "$base/",
                        "User-Agent" to DESKTOP_UA
                    )
                }
            )
        }
        emitTracks(decrypted.optJSONArray("tracks"), subtitleCallback)
    }
}

// ─────────────────────────────────────────────────────────────
// Vidrift: embed.vidrift.net/embed/tv/{id}/{s}/{e} or /embed/movie/{id}
//
// Verified on https://embed.vidrift.net/embed/tv/305551/1/1 (parent=hindidrama.net):
//   the page holds var subtitleTracks = [...]; var embedMeta = {...};
//   embedMeta.bigbangUrl is a direct HLS manifest, and every other provider
//   comes from GET /api/source/{path}?token=..&provider=..&parent=hindidrama.net
//   which answers {success, streams:[{name,url,proxyUrl,type}], maxRes}.
//   The WAF only accepts the full browser header set on both the page and api.
// ─────────────────────────────────────────────────────────────

class Vidrift : ExtractorApi() {
    override var name = "Vidrift"
    override var mainUrl = "https://embed.vidrift.net"
    override val requiresReferer = true

    companion object {
        private const val PARENT = "hindidrama.net"

        /** Header shape the WAF in front of the page accepts. */
        private val docHeaders = mapOf(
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

        /** Header shape the WAF in front of the api endpoints accepts. */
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

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // /embed/tv/{id}/{season}/{episode} or /embed/movie/{id}
        val path = url.removePrefix("$mainUrl/").substringAfter('/')
        val type = path.substringBefore('/')
        val subPath = when (type) {
            "tv" -> path.substringBeforeLast('/').substringBeforeLast('/')
            else -> path
        }

        val page = runCatching { app.get(url, headers = docHeaders) }.getOrNull() ?: return
        val html = page.text

        val m = Regex(
            "var\\s+subtitleTracks\\s*=\\s*(\\[.*?\\]);\\s*var\\s+embedMeta\\s*=\\s*(\\{.*?\\});\\s*</script>",
            RegexOption.DOT_MATCHES_ALL
        ).find(html) ?: return

        runCatching { org.json.JSONArray(m.groupValues[1]) }.getOrNull()?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val subUrl = o.optString("url").takeIf { it.isNotBlank() } ?: continue
                val full = if (subUrl.startsWith("/")) "$mainUrl$subUrl" else subUrl
                val label = o.optString("label").ifBlank { o.optString("lang").ifBlank { "Subtitle" } }
                subtitleCallback(SubtitleFile(label, full))
            }
        }

        val meta = runCatching { JSONObject(m.groupValues[2]) }.getOrNull() ?: return

        // BigBang needs no API call: a direct HLS manifest
        meta.optString("bigbangUrl").takeIf { it.startsWith("http") }?.let {
            callback(
                newExtractorLink(source = name, name = "Vidrift · BigBang", url = it, type = ExtractorLinkType.M3U8) {
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("Referer" to "$mainUrl/")
                }
            )
        }

        // provider cascade, same order the player builds
        val token = meta.optString("playbackToken").takeIf { it.isNotBlank() } ?: return
        val providers = mutableListOf("vela", "titan", "atlas", "lyra", "orion", "iarch")
        meta.optString("provider").trim().lowercase()
            .takeIf { it.isNotEmpty() && it.matches(Regex("[a-z0-9_-]+")) }
            ?.let { hinted -> providers.remove(hinted); providers.add(0, hinted) }
        val off = runCatching {
            meta.optJSONArray("off")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }
        }.getOrNull() ?: emptyList()
        val active = providers.filter { it !in off }

        for (provider in active) {
            runCatching {
                val api = "$mainUrl/api/source/$subPath" +
                    "?token=${java.net.URLEncoder.encode(token, "UTF-8")}" +
                    "&provider=$provider&parent=$PARENT"
                val res = app.get(
                    api,
                    headers = xhrHeaders + mapOf(
                        "Origin" to mainUrl,
                        "Referer" to url
                    )
                )
                val obj = JSONObject(res.text)
                if (!obj.optBoolean("success", false)) return@runCatching
                val streams = obj.optJSONArray("streams") ?: return@runCatching
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val streamUrl = s.optString("url").ifBlank { s.optString("proxyUrl") }
                        .takeIf { it.isNotBlank() } ?: continue
                    val full = if (streamUrl.startsWith("/")) "$mainUrl$streamUrl" else streamUrl
                    val label = s.optString("name").ifBlank { provider.replaceFirstChar { it.uppercase() } }
                    val kind = s.optString("type")
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "Vidrift · $label",
                            url = full,
                            type = if (kind == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$mainUrl/"
                        }
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Vidly: vidly.pro/tv/{tmdbId}/{season}/{episode} (also /movie/{id})
//
// Next.js player. The embed page's RSC payload carries the Player props
// ({"media":{"kind":"tv","tmdbId":...},"token":"..."}). Playback data comes
// from GET /api/sources?kind=..&provider={id}&t={token}&tmdb=..&s=..&e=..
// whose body is "v1." + base64url(header(12) + XOR-ciphered JSON) - the
// cipher (FNV-1a seeded keystream) was ported 1:1 from the site's chunk and
// round-trip verified against the real JS. /api/* sits behind Cloudflare, so
// the requests run through CloudflareKiller (WebView on device).
// Subtitles: GET /api/subtitles?kind=..&tmdb=..&s=..&e=..
// ─────────────────────────────────────────────────────────────

class Vidly : ExtractorApi() {
    override var name = "Vidly"
    override var mainUrl = "https://vidly.pro"
    override val requiresReferer = true

    companion object {
        /** one shared killer so the clearance cookie is reused across calls */
        private val cf by lazy { CloudflareKiller() }

        /** seed constant of the v1 payload cipher (vidly chunk 540) */
        private const val CIPHER_KEY = "vY7#qL2!mZ9@wK4$"
    }

    /** FNV-1a over the seed constant + header bytes, four dword seeds. */
    private fun deriveDwords(header: ByteArray): IntArray {
        return IntArray(4) { n ->
            var s = 0x811c9dc5.toInt() xor (0x9e3779b9.toInt() * n)
            for (ch in CIPHER_KEY) s = (s xor ch.code) * 0x1000193
            for (b in header) s = (s xor (b.toInt() and 0xFF)) * 0x1000193
            s
        }
    }

    /** the XOR keystream of the v1 payload cipher */
    private fun cipher(body: ByteArray, header: ByteArray): ByteArray {
        fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))
        val seed = deriveDwords(header)
        var n = seed[0]; var s = seed[1]; var l = seed[2]; var a = seed[3]
        val out = ByteArray(body.size)
        var r = 0
        for (t in body.indices) {
            if (t and 3 == 0) {
                // js: e=(n+s)|0; n=s^(s>>>9); s=l+(l<<3);
                //     l=rotl(l,21)+(e=e+(a=a+1)); r=e>>>0
                var e = n + s
                n = s xor (s ushr 9)
                s = l + (l shl 3)
                e = e + (a + 1)
                l = rotl(l, 21) + e
                a += 1
                r = e
            }
            out[t] = (body[t].toInt() xor (r ushr ((t and 3) * 8) and 0xFF)).toByte()
        }
        return out
    }

    private fun decodePayload(payload: String): JSONObject {
        val b64 = payload.removePrefix("v1.")
            .replace("-", "+").replace("_", "/")
            .let { it + "=".repeat((4 - it.length % 4) % 4) }
        val raw = Base64.decode(b64, Base64.DEFAULT)
        require(raw.size > 12) { "payload too short" }
        val plain = cipher(raw.copyOfRange(12, raw.size), raw.copyOfRange(0, 12))
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // /tv/{tmdbId}/{season}/{episode} or /movie/{tmdbId}
        val parts = url.removePrefix("$mainUrl/").split('/')
        val kind = parts.getOrNull(0) ?: return
        val tmdb = parts.getOrNull(1) ?: return
        val season = parts.getOrNull(2)?.toIntOrNull() ?: 1
        val episode = parts.getOrNull(3)?.toIntOrNull() ?: 1

        val page = runCatching {
            app.get(url, referer = referer ?: "https://hindidrama.net/")
        }.getOrNull() ?: return
        val html = page.text

        // the RSC payload ships the token twice: once plain, once JS-escaped
        val token = Regex(""""token":"([A-Za-z0-9._-]{16,})"""").find(html)?.groupValues?.get(1)
            ?: Regex(""""token\\":\\"([A-Za-z0-9._-]{16,})\\"""").find(html)?.groupValues?.get(1)
            ?: return

        val baseHeaders = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "*/*",
            "Referer" to url,
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        )

        fun apiUrl(provider: String): String =
            "$mainUrl/api/sources?kind=$kind&provider=$provider&t=$token&tmdb=$tmdb" +
                (if (kind == "tv") "&s=$season&e=$episode" else "")

        suspend fun fetchSources(provider: String): JSONObject? = runCatching {
            val res = app.get(apiUrl(provider), headers = baseHeaders, interceptor = cf)
            if (!res.isSuccessful) return@runCatching null
            val body = res.text
            if (!body.startsWith("v1.")) return@runCatching null
            decodePayload(body)
        }.getOrNull()

        // 1. initial call (provider empty) -> servers list
        val initial = fetchSources("") ?: return

        // 2. subtitles
        runCatching {
            val subUrl = "$mainUrl/api/subtitles?kind=$kind&tmdb=$tmdb" +
                (if (kind == "tv") "&s=$season&e=$episode" else "")
            val res = app.get(subUrl, headers = baseHeaders, interceptor = cf)
            val obj = JSONObject(res.text)
            val subs = obj.optJSONArray("subtitles") ?: return@runCatching
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                val label = s.optString("label").ifBlank { s.optString("lang").ifBlank { "Subtitle" } }
                subtitleCallback(SubtitleFile(label, u))
            }
        }

        // 3. walk the servers (the initial provider's streams + each listed server)
        val servers = mutableListOf<Pair<String, String>>()
        initial.optJSONArray("servers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val id = s.optString("id")
                if (id.isNotBlank()) servers.add(id to s.optString("label").ifBlank { id })
            }
        }

        val seenUrls = HashSet<String>()
        suspend fun emit(providerLabel: String, obj: JSONObject) {
            val streams = obj.optJSONArray("streams") ?: return
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                val u = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                if (!seenUrls.add(u)) continue
                val quality = s.optString("quality").ifBlank { "Auto" }
                val kind2 = s.optString("type")
                callback(
                    newExtractorLink(
                        source = name,
                        name = "Vidly ${if (providerLabel.isNotBlank()) "· $providerLabel" else ""}",
                        url = u,
                        type = if (kind2 == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                    ) {
                        this.quality = getQualityFromName(quality)
                        this.referer = "$mainUrl/"
                    }
                )
            }
        }

        emit("", initial)
        for ((id, label) in servers) {
            val obj = fetchSources(id) ?: continue
            emit(label, obj)
        }
    }
}

// ─────────────────────────────────────────────────────────────
// Routing: send each hindidrama server url to its extractor
// ─────────────────────────────────────────────────────────────

object HindiDramaExtractors {
    private val abyss = Abyss()
    private val lulu = LuluStream()
    private val earn = Earnvids()
    private val vidara = Vidara()
    private val vidmoly = Vidmoly()
    private val streamtape = StreamTape()
    private val upbolt = Upbolt()
    private val byse = Byse()
    private val vidrift = Vidrift()
    private val vidly = Vidly()

    /**
     * Routes one iframe url from the /embed/ sources map to its extractor.
     * Unknown hosts fall through to CloudStream's built-in extractors.
     * Returns true when a custom extractor handled the url.
     */
    suspend fun route(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val u = url.lowercase()
        return try {
            when {
                u.contains("bysebuho.com") || u.contains("bysetayico") ->
                    byse.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("abyssplayer") || u.contains("absplayer.xyz") ->
                    abyss.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("lulustream") || u.contains("luluvdo") ->
                    lulu.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("morencius") || u.contains("earnvids") ->
                    earn.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("vidara.to") ->
                    vidara.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("vidmoly") ->
                    vidmoly.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("streamtape") ->
                    streamtape.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("upbolt.to") ->
                    upbolt.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("vidly.pro") ->
                    vidly.getUrl(url, referer, subtitleCallback, callback).let { true }

                u.contains("vidrift.net") ->
                    vidrift.getUrl(url, referer, subtitleCallback, callback).let { true }

                else -> {
                    loadExtractor(url, referer, subtitleCallback, callback)
                    true
                }
            }
        } catch (_: Exception) {
            // one dead server must never kill the others
            false
        }
    }
}
