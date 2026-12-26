package com.hindidrama

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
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
 * Upbolt, Moly, Stream). The server set is parsed fresh at runtime, so any
 * host the site adds later still flows through HindiDramaExtractors.route()
 * (custom extractor first, CloudStream built-ins after). Every host found
 * across a full crawl of all 455 movie/series pages is handled here:
 *
 *  - player.abyssplayer.com (absplayer.xyz is domain-locked and stays empty)
 *  - lulustream.com (redirects to live mirror)  -> StreamHG JWPlayer unpack
 *  - morencius.com ("Earn")                     -> StreamHG JWPlayer unpack
 *  - vidara.to                                  -> POST /api/stream
 *  - vidmoly.biz / vidmoly.org                  -> jwplayer file
 *  - streamtape.com                             -> robotlink substring chain
 *  - upbolt.to                                  -> POST /dl op=embed
 *  - bysebuho.com                               -> see Byse below
 *  - vidly.pro (VidHD)                           -> see Vidly below
 *  - embed.vidrift.net (VidHD2)                 -> see Vidrift below
 *
 * Everything below was verified against the live pages; each block notes the
 * exact page it was derived from.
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
// Live flow (verified end to end, 2026-12-25, plain HTTP only - no WebView):
//  1. GET  {origin}/api/videos/{code}/embed/details  (x-embed-* headers)
//      -> { embed_frame_url: https://<frame-host>/<rotating-prefix>/{code} }
//      The frame host is the ONLY origin that accepts POSTs; the main host
//      WAF-rejects them, which is why the old direct flow was dead.
//  2. POST {frame}/api/videos/access/challenge {} -> {challenge_id, nonce}
//  3. POST {frame}/api/videos/access/attest {challenge_id, nonce, signature,
//      public_key(ES256 JWK), client{...}, storage{}, attributes{entropy}}
//      signature = base64url(P1363 r||s of SHA256withECDSA(nonce)).
//      The full browser-like client object matters: a minimal one is rejected
//      as "automated access blocked"; with it the call works over plain TLS.
//      -> {token, viewer_id, device_id, confidence}
//  4. POST {frame}/api/videos/{code}/embed/captcha {fingerprint} -> PoW
//  5. Solve i: leadingZeroBits(hash(nonce + ":" + i)) >= difficulty.
//      hash is the site's custom ChaCha-like mixer (pow bundle); the input
//      bytes are latin-1 AND UNSIGNED - signed byte math breaks the search.
//  6. POST .../captcha/verify {pow_token, solution, fingerprint} -> {token}
//  7. POST .../embed/playback {fingerprint} + X-Captcha-Token
//      -> {playback{version, key_parts[], iv, payload}}
//  8. AES-256-GCM, key = b64d(key_parts[v-1]) + b64d(key_parts[31-v-1])
//      (both indices 1-based on the pair [version, 31-version])
//      -> {sources[], tracks[], poster_url}
// ─────────────────────────────────────────────────────────────

class Byse : ExtractorApi() {
    override var name = "Byse"
    override var mainUrl = "https://bysebuho.com"
    override val requiresReferer = true

    /** the site's custom stream hash (ChaCha-like mixing), from the pow bundle */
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
            // latin-1 byte value 0..255 - the JS feeds Uint8Array
            t[0] = t[0] + (b.toInt() and 0xFF)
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
                a = a xor (r[(i + 1) and et] * -1640531535)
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
                i = i xor (l * -2048144777)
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

    private fun b64Url(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** P-256 keypair + SHA256withECDSA(nonce) -> JWK + base64url(r||s). */
    private fun attestSignature(nonce: String): Pair<JSONObject, String>? = runCatching {
        val kpg = java.security.KeyPairGenerator.getInstance("EC")
        kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val sig = java.security.Signature.getInstance("SHA256withECDSA")
        sig.initSign(kp.private)
        sig.update(nonce.toByteArray(Charsets.UTF_8))
        val der = sig.sign()

        // DER SEQUENCE{ INTEGER r, INTEGER s } -> left-padded 32-byte r||s
        var idx = 2 // skip SEQUENCE tag + length
        fun readInteger(): java.math.BigInteger {
            check(der[idx].toInt() == 0x02) { "bad DER" }
            val len = der[idx + 1].toInt() and 0xFF
            idx += 2
            val v = java.math.BigInteger(1, der.copyOfRange(idx, idx + len))
            idx += len
            return v
        }
        fun to32(v: java.math.BigInteger): ByteArray {
            val b = v.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
            return if (b.size == 32) b else ByteArray(32 - b.size) + b
        }
        val p1363 = to32(readInteger()) + to32(readInteger())

        val pub = (kp.public as java.security.interfaces.ECPublicKey).w
        fun coord(v: java.math.BigInteger) = b64Url(to32(v))
        val jwk = JSONObject()
            .put("kty", "EC")
            .put("crv", "P-256")
            .put("alg", "ES256")
            .put("ext", true)
            .put("key_ops", org.json.JSONArray().put("verify"))
            .put("x", coord(pub.affineX))
            .put("y", coord(pub.affineY))
        jwk to b64Url(p1363)
    }.getOrNull()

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

        // x-embed headers describe the parent page (hindidrama.net)
        val embedHeaders = mapOf(
            "x-embed-origin" to (urlOrigin(referer ?: "")?.substringAfter("//") ?: "hindidrama.net"),
            "x-embed-referer" to (referer ?: "https://hindidrama.net/"),
            "x-embed-parent" to url
        )
        fun apiHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> =
            mapOf(
                "User-Agent" to DESKTOP_UA,
                "Accept" to "*/*",
                "Accept-Language" to "en-US,en;q=0.9",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin"
            ) + embedHeaders + extra

        // 1. details -> live frame host (POSTs are only accepted there)
        val details = runCatching {
            app.get("$base/api/videos/$code/embed/details", headers = apiHeaders(mapOf("Referer" to url))).text
        }.getOrNull() ?: return
        val frame = Regex(""""embed_frame_url"\s*:\s*"(https://[^/]+)""").find(details)
            ?.groupValues?.getOrNull(1) ?: base

        // 2-3. attestation (challenge -> signed nonce -> fingerprint)
        val fpJson = runCatching {
            val challenge = JSONObject(
                app.post(
                    "$frame/api/videos/access/challenge",
                    headers = apiHeaders(mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")),
                    requestBody = "{}".toRequestBody("application/json".toMediaType())
                ).text
            )
            val nonce = challenge.optString("nonce")
            val (jwk, signature) = attestSignature(nonce) ?: return
            val attest = JSONObject()
                .put("viewer_id", "")
                .put("device_id", "")
                .put("challenge_id", challenge.optString("challenge_id"))
                .put("nonce", nonce)
                .put("signature", signature)
                .put("public_key", jwk)
                .put(
                    "client",
                    JSONObject()
                        .put("user_agent", DESKTOP_UA)
                        .put("languages", org.json.JSONArray(listOf("en-US", "en")))
                        .put("timezone", "Asia/Colombo")
                        .put("screen_width", 1920).put("screen_height", 1080).put("color_depth", 24)
                        .put("pixel_ratio", 1.0)
                        .put("hardware_concurrency", 8).put("device_memory", 8).put("touch_points", 0)
                        .put("webgl_vendor", "Google Inc. (NVIDIA)")
                        .put("webgl_renderer", "ANGLE (NVIDIA, NVIDIA GeForce GTX 1650 Direct3D11 vs_5_0 ps_5_0, D3D11)")
                        .put("pointer_type", "mouse")
                        .put("extra", JSONObject().put("vendor", "Google Inc.").put("appVersion", DESKTOP_UA.removePrefix("Mozilla/")))
                        // real browser shape: {wd, gl, pt, pf, ow, oh, av, sc, wk}
                        // (verified from the live pow bundle's Ar() builder)
                        .put(
                            "environment",
                            JSONObject()
                                .put("wd", "false")
                                .put("gl", 0)
                                .put("pt", 0)
                                .put("pf", "Win32")
                                .put("ow", 1920)
                                .put("oh", 1040)
                                .put("av", true)
                                .put("sc", true)
                                .put("wk", JSONObject().put("ua", DESKTOP_UA).put("pf", "Win32"))
                        )
                )
                .put("storage", JSONObject())
                .put("attributes", JSONObject().put("entropy", "medium"))
            JSONObject(
                app.post(
                    "$frame/api/videos/access/attest",
                    headers = apiHeaders(mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")),
                    requestBody = attest.toString().toRequestBody("application/json".toMediaType())
                ).text
            )
        }.getOrNull()
        val fingerprint = fpJson?.let {
            JSONObject().put("token", it.optString("token"))
                .put("viewer_id", it.optString("viewer_id"))
                .put("device_id", it.optString("device_id"))
                .put("confidence", it.optDouble("confidence", 0.5))
        }

        // 4. captcha challenge
        val challenge = runCatching {
            JSONObject(
                app.post(
                    "$frame/api/videos/$code/embed/captcha",
                    headers = apiHeaders(mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")),
                    requestBody = (fingerprint?.let { JSONObject().put("fingerprint", it) } ?: JSONObject())
                        .toString().toRequestBody("application/json".toMediaType())
                ).text
            )
        }.getOrNull() ?: return

        val nonce = challenge.optString("pow_nonce")
        val difficulty = challenge.optInt("pow_difficulty", 0)
        val powToken = challenge.optString("pow_token")
        val expires = challenge.optLong("expires_in", 30)
        val solution = solvePow(nonce, difficulty, System.currentTimeMillis() + expires.coerceIn(10, 90) * 1000L)
            ?: return

        // 5. verify -> captcha token
        val verified = runCatching {
            val body = JSONObject().put("pow_token", powToken).put("solution", solution)
            fingerprint?.let { body.put("fingerprint", it) }
            JSONObject(
                app.post(
                    "$frame/api/videos/$code/embed/captcha/verify",
                    headers = apiHeaders(mapOf("Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json")),
                    requestBody = body.toString().toRequestBody("application/json".toMediaType())
                ).text
            )
        }.getOrNull() ?: return
        if (verified.optString("status") != "ok") return
        val captchaToken = verified.optString("token")

        // 6. playback (POST, fingerprint body, X-Captcha-Token)
        val playbackText = runCatching {
            val body = JSONObject()
            fingerprint?.let { body.put("fingerprint", it) }
            app.post(
                "$frame/api/videos/$code/embed/playback",
                headers = apiHeaders(
                    mapOf(
                        "Referer" to "$frame/", "Origin" to frame, "Content-Type" to "application/json",
                        "X-Captcha-Token" to captchaToken
                    )
                ),
                requestBody = body.toString().toRequestBody("application/json".toMediaType())
            ).text
        }.getOrNull() ?: return

        val root = runCatching { JSONObject(playbackText) }.getOrNull() ?: return
        val playback = root.optJSONObject("playback") ?: return

        // 7. decrypt: AES-256-GCM, key parts [version, 31-version] (1-based).
        //    version arrives as a JSON string ("v1") on some builds - parse leniently.
        val decrypted = runCatching {
            val v = playback.opt("version").let {
                when (it) {
                    is Int, is Long -> (it as Number).toInt()
                    else -> it?.toString()?.trim()?.removePrefix("v")?.toIntOrNull() ?: 1
                }
            }
            val parts = playback.optJSONArray("key_parts") ?: return
            val i1 = v
            val i2 = 31 - v
            if (i1 < 1 || i2 < 1 || i1 > parts.length() || i2 > parts.length()) return
            val key = b64UrlDecode(parts.optString(i1 - 1)) + b64UrlDecode(parts.optString(i2 - 1))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, b64UrlDecode(playback.optString("iv")))
            )
            JSONObject(String(cipher.doFinal(b64UrlDecode(playback.optString("payload"))), Charsets.UTF_8))
        }.getOrNull() ?: return

        emitTracks(root.optJSONArray("tracks"), subtitleCallback)
        val sources = decrypted.optJSONArray("sources") ?: return
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val streamUrl = src.optString("url").takeIf { it.startsWith("http") } ?: continue
            // The site serves a 60s "This website copies videos without permission"
            // warning clip (identical file id, ~759KB, 99kbps) instead of the real
            // video when it decides the embedder is not authorised - verified live:
            // even a real Chrome with the site's own iframe handshake gets this
            // clip for such uploads, so it is a server-side decision, not an
            // extractor bug. Emitting it just plays a 60s error video, so skip it
            // and let the app fall back to the other servers (lulustream etc.).
            if (isWarningClip(src)) continue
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
                    this.referer = frame
                    this.headers = mapOf(
                        "Referer" to "$frame/",
                        "User-Agent" to DESKTOP_UA
                    )
                }
            )
        }
        emitTracks(decrypted.optJSONArray("tracks"), subtitleCallback)
    }

    /**
     * Signature of the anti-hotlink warning clip the API returns in place of the
     * real video: ~759KB, ~99kbps "1080p" single file. A real episode or movie is
     * orders of magnitude larger, so anything at or under ~1.5MB and ~200kbps is
     * the dummy clip.
     */
    private fun isWarningClip(src: org.json.JSONObject): Boolean {
        val size = src.optLong("size_bytes", 0)
        val bitrate = src.optLong("bitrate_kbps", 0)
        if (size in 1..1_500_000) return true
        if (bitrate in 1..200) return true
        return false
    }
}

// ─────────────────────────────────────────────────────────────
// Vidrift: embed.vidrift.net/embed/tv/{id}/{s}/{e} or /embed/movie/{id}
//
// Verified live on https://embed.vidrift.net/embed/tv/305551/1/1:
//  - the page loads over plain HTTP and carries
//    var subtitleTracks = [...]; var embedMeta = {...}; plus the /p-*.js player.
//    embedMeta holds the playbackToken, baked bigbang links (Url/Fallback/Last),
//    evion/vexon/selfhost urls, orionStreams and the off list.
//  - the provider cascade lives in the player script:
//    var providers = ['orion','vela','titan','atlas','lyra','iarch'] with
//    'rigel' spliced in when embedMeta.rigel is set, plus a seeded opt-in list
//    (saturn, mars, vega, quasar, night, turbo, prime, cine, comet, star,
//    earth, selfhost, vexon, evion) and any provider the embed page hints at.
//  - GET /api/source/{path}?token=..&provider=..&parent=.. answers
//    {success, source, maxRes, streams[{url|proxyUrl, type, name, provider,
//    direct, rungs[]}], subtitles[]}. The ONE header the WAF insists on is
//    Sec-Fetch-Dest: empty - without it every client gets a 403 block page,
//    with it the endpoint answers plain HTTP (verified with OkHttp-shaped
//    clients; no WebView is needed for the API itself).
//  - every stream entry may carry rungs[] (mp4 quality ladder: width/height/
//    url) - each rung is emitted as its own link so quality picks work.
//  - rigel mp4s are served with a no-referrer policy (any Referer gets a 429);
//    the embed's own proxies and the hls CDNs need the embed as referer.
//  - subtitles come from three places: the page's subtitleTracks (all
//    languages, /api/subtitles/...), per-provider API subtitles and
//    bigbangSubtitles; /api/subtitles is not WAF-gated.
// ─────────────────────────────────────────────────────────────

class Vidrift : ExtractorApi() {
    override var name = "Vidrift"
    override var mainUrl = "https://embed.vidrift.net"
    override val requiresReferer = true

    companion object {
        private const val PARENT = "hindidrama.net"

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
        o: org.json.JSONObject,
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
        subtitleCallback(
            newSubtitleFile(label, u) {
                this.headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$mainUrl/"
                )
            }
        )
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

        val seenSubs = HashSet<String>()
        val seenUrls = HashSet<String>()

        suspend fun emitLink(
            label: String,
            streamUrl: String?,
            isMp4: Boolean,
            refererOrNull: Boolean,
            quality: Int = Qualities.Unknown.value
        ) {
            val u = absolutize(streamUrl) ?: return
            if (!seenUrls.add(u)) return
            val linkReferer = if (refererOrNull) null else "$mainUrl/"
            callback(
                newExtractorLink(
                    source = name,
                    name = "Vidrift · $label",
                    url = u,
                    type = if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                ) {
                    this.quality = quality
                    // rigel mp4s 429 with any Referer (browser no-referrer policy);
                    // everything else needs the embed origin as referer
                    this.referer = linkReferer ?: ""
                    this.headers = if (linkReferer == null) mapOf(
                        "User-Agent" to DESKTOP_UA
                    ) else mapOf(
                        "User-Agent" to DESKTOP_UA,
                        "Referer" to "$mainUrl/"
                    )
                }
            )
        }

        // 2. page subtitle tracks (all languages)
        runCatching {
            Regex("var\\s+subtitleTracks\\s*=\\s*(\\[.*?\\]);", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.getOrNull(1)
        }.getOrNull()?.let { arrTxt ->
            runCatching { org.json.JSONArray(arrTxt) }.getOrNull()?.let { arr ->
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
                callback(
                    newExtractorLink(
                        source = name, name = "Vidrift · Orion", url = u,
                        type = if (kind == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf("Referer" to "$mainUrl/")
                    }
                )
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

// ─────────────────────────────────────────────────────────────
// Vidly: vidly.pro/tv/{tmdbId}/{season}/{episode} (also /movie/{id})
//
// Live findings (2026-12-25):
//  - the embed page is a Next.js app that AUTO-PLAYS (<video playsInline>).
//  - the page body contains TWO "token" strings: the RSC player token
//    (in the escaped form \"token\":\"xxx.yyy\" - two dot-separated segments)
//    and the Cloudflare beacon token ("token":"<32 hex>"). Only the player
//    token works for /api/sources - matching the beacon token was the old
//    extractor's fatal bug.
//  - /api/sources?kind=..&provider=&t={playerToken}&tmdb=..&s=..&e=.. sits
//    behind a Cloudflare WAF that TLS-fingerprints clients, so the call is
//    routed through CloudflareKiller, and if that still fails the whole embed
//    page is loaded in a WebView and the auto-playing master.m3u8 (or mp4)
//    is intercepted instead.
//  - the /api/sources body is "v1." + base64url(header(12) + XOR-ciphered
//    JSON); the cipher (FNV-1a seeded keystream) was ported 1:1 from the
//    site's chunk and round-trip verified against the real JS.
//  - Subtitles: GET /api/subtitles?kind=..&tmdb=..&s=..&e=.. (same WAF).
// ─────────────────────────────────────────────────────────────

class Vidly : ExtractorApi() {
    override var name = "Vidly"
    override var mainUrl = "https://vidly.pro"
    override val requiresReferer = true

    companion object {
        /** one shared killer so the clearance cookie is reused across calls */
        private val cf by lazy { CloudflareKiller() }

        /** seed constant of the v1 payload cipher (vidly player chunk) */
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

    /**
     * The player token lives in the RSC payload in escaped form
     * ("token":"xxx.yyy") and consists of two dot-separated segments -
     * unlike the Cloudflare beacon token (32 hex chars, plain form, and
     * inside a data-cf-beacon attribute). Both forms are collected, the
     * beacon token is filtered out.
     */
    private fun playerToken(html: String): String? {
        val candidates = ArrayList<String>()
        Regex("""[\\]"token[\\]?:[\\]?[\\]"([A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)[\\]"""")
            .findAll(html).forEach { candidates.add(it.groupValues[1]) }
        Regex(""""token":"([A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)"""")
            .findAll(html).forEach { candidates.add(it.groupValues[1]) }
        return candidates.firstOrNull { cand ->
            cand.length >= 16 &&
                cand.count { it == '.' } >= 1 &&
                !cand.matches(Regex("[0-9a-f]{32}"))
        }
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

        val baseHeaders = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "*/*",
            "Referer" to url,
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        )

        fun apiUrl(provider: String, token: String): String =
            "$mainUrl/api/sources?kind=$kind&provider=$provider&t=$token&tmdb=$tmdb" +
                (if (kind == "tv") "&s=$season&e=$episode" else "")

        val directEmitted = runCatching { directApiChain(url, kind, tmdb, season, episode, baseHeaders, subtitleCallback, callback) }
            .getOrDefault(false)

        if (!directEmitted) {
            webviewIntercept(url, subtitleCallback, callback)
        }
    }

    /**
     * Direct API chain (page token -> /api/sources -> every server), routed
     * through CloudflareKiller for the WAF. Returns true when at least one
     * link was emitted.
     */
    private suspend fun directApiChain(
        url: String,
        kind: String,
        tmdb: String,
        season: Int,
        episode: Int,
        baseHeaders: Map<String, String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val page = runCatching {
            app.get(url, referer = "https://hindidrama.net/").text
        }.getOrNull() ?: return false
        val token = playerToken(page) ?: return false

        suspend fun fetchSources(provider: String): JSONObject? = runCatching {
            val api = "$mainUrl/api/sources?kind=$kind&provider=$provider&t=$token&tmdb=$tmdb" +
                (if (kind == "tv") "&s=$season&e=$episode" else "")
            val res = app.get(api, headers = baseHeaders, interceptor = cf)
            if (!res.isSuccessful) return@runCatching null
            val body = res.text
            if (!body.startsWith("v1.")) return@runCatching null
            decodePayload(body)
        }.getOrNull()

        // 1. initial call (no provider) -> auto-play streams + servers list
        val initial = fetchSources("") ?: return false

        // 2. subtitles (same WAF, best effort)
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

        val seenUrls = HashSet<String>()
        var emitted = false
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
                        name = "Vidly" + (if (providerLabel.isNotBlank()) " · $providerLabel" else ""),
                        url = u,
                        type = if (kind2 == "mp4") ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                    ) {
                        this.quality = getQualityFromName(quality)
                        this.referer = "$mainUrl/"
                    }
                )
                emitted = true
            }
        }

        emit("", initial)

        // 3. every server the payload lists (new servers appear automatically)
        initial.optJSONArray("servers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val id = s.optString("id")
                if (id.isBlank()) continue
                val obj = fetchSources(id) ?: continue
                emit(s.optString("label").ifBlank { id }, obj)
            }
        }
        return emitted
    }

    /**
     * Fallback: load the auto-playing embed page in a WebView and intercept
     * the master playlist (or mp4) the player requests. The stream needs the
     * WebView's own User-Agent + Referer.
     */
    private suspend fun webviewIntercept(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        runCatching {
            val req = WebViewResolver(
                interceptUrl = Regex("https?://.*\\.(?:m3u8|mp4)(?:\\?|#|$)"),
                userAgent = null,
                useOkhttp = false,
                timeout = 45_000L
            ).resolveUsingWebView(url = url, referer = "https://hindidrama.net/").first
                ?: return@runCatching
            val streamUrl = req.url.toString()
            val isMp4 = streamUrl.substringBefore('?').endsWith(".mp4")
            callback(
                newExtractorLink(
                    source = name,
                    name = "Vidly",
                    url = streamUrl,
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
     * The sources map is parsed at runtime, so hosts the site adds later
     * simply land in the else branch and go through CloudStream's built-in
     * extractor registry - no update needed for new servers.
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

                u.contains("vidara.") ->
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
