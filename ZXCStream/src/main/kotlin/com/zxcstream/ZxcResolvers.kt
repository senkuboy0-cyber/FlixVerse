package com.zxcstream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolvers for the six watch-page servers of zxcstream.com/watch/{movie|tv}/... :
 *
 *  - Main Server  : vidstuck.cc      - /backend/happynewyear token + /backend/servers list
 *  - Backup I     : zxcstream.cc     - /backend_/gay token + /backend_/sources list (same engine)
 *  - Backup II    : vidbolt.st       - embed __vbTok + /api/resolve with x-vb-token header
 *  - Backup III   : vidfast.vc       - WebView intercept of the decrypted m3u8 (VFM3 too
 *                                      complex to replicate statically) + opensubs subtitles
 *  - Backup IV    : vaplayer.ru      - va_src wrapper + cst-captcha (solved with image
 *                                      matching) + streamdata api + wasm stream_urls +
 *                                      per-host gen_token playlist
 *  - Backup V     : player.cinezo.live - 6 internal servers (jennifer punkflix json, anne
 *                                      vidgold HLS, scarlet/zendaya yenime, berlin/sadie
 *                                      flikhub) - media needs Referer player.cinezo.live
 *
 * The vidstuck engine (Main + Backup I) discovers its internal server list from the
 * embed page's JS chunk, so new internal servers appear without extension updates.
 */
object ZxcResolvers {

    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // The vidstuck/zxcstream.cc/vidbolt backends sit behind Cloudflare rules that
    // reject requests without the full sec-fetch header set a browser sends
    // (verified live: 403/404 with UA+Referer alone, 200 with Sec-Fetch-*).
    private fun xhrHeaders(origin: String): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to origin,
        "Referer" to "$origin/",
        "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
    )

    // iframe-style navigation headers (for loading embed pages)
    private fun iframeHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to referer,
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "cross-site",
        "Upgrade-Insecure-Requests" to "1",
    )

    // ==================== crypto ====================

    /** OpenSSL-compatible "Salted__" EVP KDF (MD5) + AES-CBC. */
    private fun evpkdfKeyIv(password: String, salt: ByteArray): Pair<ByteArray, ByteArray> {
        var d = ByteArray(0)
        var prev = ByteArray(0)
        val blocks = mutableListOf<ByteArray>()
        val md = MessageDigest.getInstance("MD5")
        while (d.size < 48) {
            md.reset()
            md.update(prev)
            md.update(password.toByteArray())
            md.update(salt)
            prev = md.digest()
            blocks.add(prev)
            d = blocks.fold(ByteArray(0)) { acc, b -> acc + b }
        }
        return d.copyOfRange(0, 32) to d.copyOfRange(32, 48)
    }

    /** Encrypt for the vidstuck "fuck"/"fToken" request signature (OpenSSL AES-256-CBC). */
    fun opensslEncrypt(plain: String, passphrase: String): String {
        val salt = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
        val (key, iv) = evpkdfKeyIv(passphrase, salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val enc = cipher.doFinal(plain.toByteArray())
        val out = "Salted__".toByteArray() + salt + enc
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
    }

    /** Decrypt the vidstuck link payloads ("Salted__" AES-256-CBC). */
    private fun opensslDecrypt(payload: String, passphrase: String): String? = runCatching {
        val raw = android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
        if (raw.size < 32 || !String(raw.copyOfRange(0, 8)).equals("Salted__", ignoreCase = true)) {
            // v3_ format: first 16 bytes are the IV, remainder AES-CBC with the raw key
            if (payload.startsWith("v3_")) {
                val body = android.util.Base64.decode(payload.removePrefix("v3_"), android.util.Base64.DEFAULT)
                val key = passphrase.toByteArray()
                if (key.size != 32 || body.size <= 16) return@runCatching null
                val iv = body.copyOfRange(0, 16)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                String(cipher.doFinal(body.copyOfRange(16, body.size)))
            } else null
        } else {
            val salt = raw.copyOfRange(8, 16)
            val (key, iv) = evpkdfKeyIv(passphrase, salt)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(raw.copyOfRange(16, raw.size)))
        }
    }.getOrNull()

    /** Decrypt a link with either key format used across the vidstuck flavors. */
    fun decryptLink(enc: String, key: String): String? =
        opensslDecrypt(enc, key) ?: opensslDecrypt("v3_$enc", key)

    // ==================== vidstuck engine (Main Server + Backup I) ====================

    enum class VidstuckFlavor { MAIN, BACKUP1 }

    /** Obfuscated request field names, decoded from the players' JS chunks.
     *  NOTE: vidstuck rotates these between deployments - re-decode from the
     *  /_next chunk that calls /backend/happynewyear when 400 "Invalid request"
     *  comes back (string-array obfuscator, AES link key stays stable). */
    private object Fields {
        // vidstuck.cc (main) - live-captured + decoded (2026-12-25 rotation)
        val main = mapOf(
            "id" to "a8f31c9e72d64b0523f3a3b1",
            "mediaType" to "2e484503e19d234a332337b548c610",
            "path" to "c8a35f7e2f3a3c6e73429223d5310",
            "ts" to "7c4e91b2d8f53603ae3218f306",
            "token" to "e2a76d4c91b3840d32c523b8406",
            "title" to "9f3b72d1c6e5302923e43c6583f20",
            "year" to "b6d28f41a9470349262b310",
            "date" to "a4d821e79f246c8154e72230",
            "season" to "3e8a51d3cf44e5f722393c410",
            "episode" to "f1c74b92881f5a7293b640d",
            "imdbId" to "6d2f9153ea334d1f8223e3745c10",
            "sig" to "fuck",
        )
        // zxcstream.cc (backup 1) - live-captured FIELD_MAP (unchanged this rotation)
        val backup1 = mapOf(
            "id" to "a8f31c9e72d64b05f341a3ecb310",
            "mediaType" to "2b7e4683433503e19d234a337b548c610",
            "path" to "c8a35f719e20f134a3c6e73429d5310",
            "ts" to "7c4e91b2d8f5360343ae671285f306",
            "token" to "e2a76d4c91b343843506d9c523b8406",
            "title" to "9f3b72d1c6e8534032b9e43c6583f20",
            "year" to "b6d28f41a94c370e3c34a926b310",
            "season" to "3e8a51d347cf94a643e5f7293c410",
            "episode" to "f1c74b3492a806831f5a729b640d",
            "imdbId" to "6d2f91ac534e7ba6334d1f82e3745c10",
            "date" to "a4d82f61eb7d93af246c8154e720",
            "sig" to "d5b92e71a4c3348306e9263384c20", // FIELD_MAP.fToken
        )
    }

    /**
     * Internal servers known today; the embed page scan adds whatever new ones appear.
     * Main (vidstuck.cc) list decoded from its SERVERS module; Backup I (zxcstream.cc)
     * serves its own set (decoded from its server-list chunk: resshin/orion/valstrax/
     * berkas/alatreon). Unknown names still 404 harmlessly.
     */
    private val knownServers = mapOf(
        VidstuckFlavor.MAIN to listOf("orion", "daedalus", "andromeda", "ursa", "atlas", "milkyway", "aquarius"),
        VidstuckFlavor.BACKUP1 to listOf("resshin", "orion", "valstrax", "berkas", "alatreon"),
    )

    // Link-decrypt keys, decoded from each player's JS chunk.
    private const val MAIN_KEY = "33f073c55f6d79123165c2153a4cd578"          // vidstuck.cc
    private const val BACKUP1_KEY = "7f4c9e2a81d63b05c4f7a9e8126d3b50e1a8c7f23d9465ab0c6e9f1d4a7b832c" // zxcstream.cc
    private const val SIG_KEY = "7f4c9e2a81d63b05c4f7a9e8126d3b50e1a8c7f23d9465ab0c6e9f1d4a7b832c"     // request sig (both)

    /**
     * Full vidstuck-engine chain for one watch server:
     *  1. discover internal servers (embed page scan + known list)
     *  2. per server: POST happynewyear/gay -> {token, ts[, sessionId]}
     *     GET servers|sources/{server}?{obfuscated params incl. token, ts,
     *     title, year, date, sessionId, season, episode, imdbId}
     *  3. decrypt links[].link, push video urls (relative -> absolutize)
     *  4. GET subtitle -> captions[] (Main only; Backup I reuses vidstuck subs)
     */
    suspend fun resolveVidstuck(
        displayServer: String,
        base: String,
        flavor: VidstuckFlavor,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        title: String = "",
        year: String = "",
        date: String = "",
        imdbId: String? = null,
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        val f = if (flavor == VidstuckFlavor.MAIN) Fields.main else Fields.backup1
        val key = if (flavor == VidstuckFlavor.MAIN) MAIN_KEY else BACKUP1_KEY
        val headers = xhrHeaders(base)
        val isTv = type == "tv"

        val servers = discoverServers(base, flavor, type, tmdbId, season, episode)

        for (server in servers) {
            runCatching {
                // token for this server
                val sigJson = JSONObject()
                sigJson.put("id", tmdbId.toString())
                sigJson.put("media_type", type)
                sigJson.put("path", server)
                if (isTv) {
                    sigJson.put("season", season)
                    sigJson.put("episode", episode)
                }
                val body = JSONObject()
                body.put(f["id"]!!, tmdbId.toString())
                body.put(f["mediaType"]!!, type)
                body.put(f["path"]!!, server)
                if (isTv) {
                    body.put(f["season"]!!, season)
                    body.put(f["episode"]!!, episode)
                }
                body.put(f["sig"]!!, opensslEncrypt(sigJson.toString(), SIG_KEY))
                val tokenUrl = if (flavor == VidstuckFlavor.MAIN)
                    "$base/backend/happynewyear" else "$base/backend_/gay"
                val tok = JSONObject(app.post(tokenUrl, json = body.stringMap(), headers = headers).text)

                val q = LinkedHashMap<String, String>()
                q[f["id"]!!] = tmdbId.toString()
                q[f["path"]!!] = server
                q[f["mediaType"]!!] = type
                q[f["ts"]!!] = tok.optString("ts")
                q[f["token"]!!] = tok.optString("token")
                q[f["title"]!!] = title
                q[f["year"]!!] = year
                q[f["date"]!!] = date
                tok.optString("sessionId").takeIf { it.isNotBlank() }?.let { q["sessionId"] = it }
                if (isTv) {
                    q[f["season"]!!] = season.toString()
                    q[f["episode"]!!] = episode.toString()
                }
                imdbId?.takeIf { it.isNotBlank() }?.let { q[f["imdbId"]!!] = it }
                val listUrl = (if (flavor == VidstuckFlavor.MAIN)
                    "$base/backend/servers/$server" else "$base/backend_/sources/$server") +
                    "?" + q.entries.joinToString("&") {
                        java.net.URLEncoder.encode(it.key, "UTF-8") + "=" +
                            java.net.URLEncoder.encode(it.value, "UTF-8")
                    }
                // The backend fleet is load-balanced and a fresh token sometimes
                // lands on a node that has not seen it yet -> "Invalid token".
                // The site's player just refetches; retry the SAME token a few
                // times before giving up (verified live: try 1-3 succeeds).
                var resp: JSONObject? = null
                for (attempt in 0 until 4) {
                    val r = runCatching { JSONObject(app.get(listUrl, headers = headers).text) }.getOrNull()
                    if (r != null && r.optBoolean("success", false)) { resp = r; break }
                    if (r != null && r.optString("error") != "Invalid token") break
                    if (attempt < 3) kotlinx.coroutines.delay(500L)
                }
                val res = resp ?: return@runCatching
                if (!res.optBoolean("success", false)) return@runCatching

                val links = res.optJSONArray("links") ?: return@runCatching
                for (i in 0 until links.length()) {
                    val l = links.optJSONObject(i) ?: continue
                    val enc = l.optString("link").takeIf { it.isNotBlank() } ?: continue
                    val url = decryptLink(enc, key) ?: continue
                    val resolution = l.optInt("resolution", 0)
                    val quality = if (resolution > 0) "${resolution}p" else null
                    val isMp4 = l.optString("type") == "mp4"
                    val abs = absolutize(url, base)
                    // CDN urls are signed - they play without any referer
                    linkCb(displayServer, server, abs, quality, isMp4, null)
                }
            }
        }

        // --- subtitles: /backend/subtitle on the MAIN flavor (Backup I has none of its own;
        //     its player fetches vidstuck's, which we already push from Main Server) ---
        if (flavor == VidstuckFlavor.MAIN) {
            runCatching {
                val sigJson = JSONObject()
                sigJson.put("id", tmdbId.toString())
                sigJson.put("media_type", type)
                sigJson.put("path", "subtitle")
                if (isTv) {
                    sigJson.put("season", season)
                    sigJson.put("episode", episode)
                }
                val body = JSONObject()
                body.put(f["id"]!!, tmdbId.toString())
                body.put(f["mediaType"]!!, type)
                body.put(f["path"]!!, "subtitle")
                if (isTv) {
                    body.put(f["season"]!!, season)
                    body.put(f["episode"]!!, episode)
                }
                body.put(f["sig"]!!, opensslEncrypt(sigJson.toString(), SIG_KEY))
                val tok = JSONObject(app.post("$base/backend/happynewyear", json = body.stringMap(), headers = headers).text)

                val q = LinkedHashMap<String, String>()
                q[f["id"]!!] = tmdbId.toString()
                q[f["path"]!!] = "subtitle"
                q[f["mediaType"]!!] = type
                q[f["ts"]!!] = tok.optString("ts")
                q[f["token"]!!] = tok.optString("token")
                q[f["title"]!!] = title
                q[f["year"]!!] = year
                q[f["date"]!!] = date
                if (isTv) {
                    q[f["season"]!!] = season.toString()
                    q[f["episode"]!!] = episode.toString()
                }
                val subUrl = "$base/backend/subtitle?" + q.entries.joinToString("&") {
                    java.net.URLEncoder.encode(it.key, "UTF-8") + "=" +
                        java.net.URLEncoder.encode(it.value, "UTF-8")
                }
                val resp = JSONObject(app.get(subUrl, headers = headers).text)
                val caps = resp.optJSONArray("captions") ?: return@runCatching
                for (i in 0 until caps.length()) {
                    val c = caps.optJSONObject(i) ?: continue
                    subtitleCb(c.optString("display"), c.optString("file").takeIf { it.isNotBlank() }, null)
                }
            }
        }
    }

    /**
     * Discover the internal server names from the embed page: the player's JS
     * chunk carries them as decoded display strings. Any new server the site
     * adds shows up there; unknown ones still work because we ask the token
     * endpoint for them by name. Falls back to the known list.
     */
    private suspend fun discoverServers(
        base: String,
        flavor: VidstuckFlavor,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
    ): List<String> {
        val embedPath = if (type == "tv")
            "/embed/tv/$tmdbId/$season/$episode" else "/embed/movie/$tmdbId"
        val found = mutableListOf<String>()
        runCatching {
            val html = app.get(base + embedPath, headers = iframeHeaders("https://zxcstream.com/")).text
            // script src list -> fetch the player chunk and pull server ids out of
            // the server-list modules: {'server':'<name>'} literals are stable even
            // when the /backend path strings are hidden behind the obfuscator
            val scripts = Regex("src=\"(/_next/[^\"]+\\.js)\"").findAll(html).map { it.groupValues[1] }.toList()
            val pattern = if (flavor == VidstuckFlavor.MAIN)
                "/backend/servers/([a-z0-9]+)" else "/backend_/sources/([a-z0-9]+)"
            val serverKey = Regex("['\"]server['\"]\\s*:\\s*['\"]([a-z0-9]+)['\"]")
            for (src in scripts.take(25)) {
                runCatching {
                    val js = app.get(base + src, headers = mapOf("User-Agent" to BROWSER_UA)).text
                    Regex(pattern).findAll(js).forEach { m ->
                        val name = m.groupValues[1]
                        if (name !in found) found.add(name)
                    }
                    // obfuscated chunks hide the URL strings; the server-list module
                    // still carries them as {server:'orion'} object literals
                    serverKey.findAll(js).forEach { m ->
                        val name = m.groupValues[1]
                        if (name !in found) found.add(name)
                    }
                }
            }
        }
        // known list first so ordering stays stable; discovered unknowns appended
        val base0 = knownServers[flavor] ?: emptyList()
        val ordered = base0.toMutableList()
        found.forEach { if (it !in ordered) ordered.add(it) }
        return ordered
    }


    /** JSONObject of string values -> Map for app.post(json=...). */
    private fun JSONObject.stringMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (key in keys()) out[key] = optString(key)
        return out
    }

    private fun absolutize(url: String, base: String): String? = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> base + url
        else -> null
    }

    // ==================== Backup II: vidbolt.st ====================

    /**
     * 1. GET https://vidbolt.st/{movie|tv}/{id} embed page; its inline script carries
     *    window.__vbTok="<timestamp>.<random>" (Cloudflare requires the Sec-Fetch
     *    navigation header set - verified: 404 without, 200 with).
     * 2. GET /api/resolve?type=&id=&hevc=0[&season=&episode=] with the x-vb-token
     *    header + Sec-Fetch cors set -> {stream: {server, sources: [{url, kind,
     *    quality, language}], subtitles: [{label, url}]}}
     * The CDN urls are signed - no referer needed to play them.
     */
    suspend fun resolveVidbolt(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        runCatching {
            val embedPath = if (type == "tv") "/tv/$tmdbId/$season/$episode" else "/movie/$tmdbId"
            val embedHtml = app.get(
                "https://vidbolt.st$embedPath",
                headers = iframeHeaders("https://zxcstream.com/")
            ).text
            val tok = Regex("window\\.__vbTok=\"([^\"]+)\"").find(embedHtml)?.groupValues?.get(1)
                ?: return@runCatching

            val apiUrl = "https://vidbolt.st/api/resolve?type=$type&id=$tmdbId&hevc=0" +
                if (type == "tv") "&season=$season&episode=$episode" else ""
            val apiHeaders = mapOf(
                "User-Agent" to BROWSER_UA,
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "https://vidbolt.st$embedPath",
                "x-vb-token" to tok,
                "sec-ch-ua" to "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
                "sec-ch-ua-mobile" to "?0",
                "sec-ch-ua-platform" to "\"Windows\"",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin",
            )
            val resp = JSONObject(app.get(apiUrl, headers = apiHeaders).text)
            val stream = resp.optJSONObject("stream") ?: return@runCatching
            val sources = stream.optJSONArray("sources") ?: JSONArray()
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val srcUrl = s.optString("url").takeIf { it.isNotBlank() } ?: continue
                val quality = s.optString("quality").takeIf { it.isNotBlank() }
                val language = s.optString("language").takeIf { it.isNotBlank() }
                val kind = s.optString("kind")
                linkCb(
                    "Backup II", listOfNotNull(language).joinToString(" ").ifBlank { "Vidbolt" },
                    srcUrl, quality, kind == "mp4", null
                )
            }
            val subs = stream.optJSONArray("subtitles") ?: JSONArray()
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                subtitleCb(s.optString("label"), s.optString("url").takeIf { it.isNotBlank() }, null)
            }
        }
    }

    // ==================== Backup V: player.cinezo.live ====================

    /**
     * cinezo exposes six internal sources (ids from its own player bundle):
     *  jennifer -> https://punkflix.net/{movie|tv}/{id}[/{s}/{e}].json
     *              {stream: {original|hls, remux}, subtitles: [{language, url}]}
     *  anne     -> https://q.vidgold.vip/pk/{movie|tv}/.../index.m3u8 (direct HLS)
     *  scarlet  -> https://proxy.yenime.net/{movie|tv}?id=..&mode=json&sources=scarlet
     *  zendaya  -> same yenime proxy with sources=zendaya&hevc=1
     *  berlin   -> https://proxy1.flikhub.net/{movie|tv}?id=..&mode=json&sources=berlin&hevc=1
     *  sadie    -> same flikhub proxy with sources=sadie&hevc=1
     * media.punkflix.net streams REQUIRE Referer https://player.cinezo.live/.
     */
    private val cinezoServers = listOf(
        "jennifer" to "Jennifer 4K",
        "anne" to "Anne",
        "scarlet" to "Scarlet",
        "zendaya" to "Zendaya",
        "berlin" to "Berlin",
        "sadie" to "Sadie (Hindi)",
    )

    suspend fun resolveCinezo(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        val mediaHeaders = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to "https://player.cinezo.live/",
        )
        val jsonHeaders = mediaHeaders + mapOf("Accept" to "application/json,*/*")

        cinezoServers.forEach { (id, label) ->
            runCatching {
                val url = when (id) {
                    "jennifer" ->
                        if (type == "tv") "https://punkflix.net/tv/$tmdbId/$season/$episode.json"
                        else "https://punkflix.net/movie/$tmdbId.json"
                    "anne" ->
                        if (type == "tv") "https://q.vidgold.vip/pk/tv/$tmdbId/$season/$episode/index.m3u8"
                        else "https://q.vidgold.vip/pk/movie/$tmdbId/index.m3u8"
                    "scarlet" ->
                        if (type == "tv") "https://proxy.yenime.net/tv?id=$tmdbId&season=$season&episode=$episode&mode=json&sources=scarlet"
                        else "https://proxy.yenime.net/movie?id=$tmdbId&mode=json&sources=scarlet"
                    "zendaya" ->
                        if (type == "tv") "https://proxy.yenime.net/tv?id=$tmdbId&season=$season&episode=$episode&mode=json&sources=zendaya&hevc=1"
                        else "https://proxy.yenime.net/movie?id=$tmdbId&mode=json&sources=zendaya&hevc=1"
                    else -> {
                        val base = "https://proxy1.flikhub.net"
                        if (type == "tv") "$base/tv?id=$tmdbId&season=$season&episode=$episode&mode=json&sources=$id&hevc=1"
                        else "$base/movie?id=$tmdbId&mode=json&sources=$id&hevc=1"
                    }
                }

                if (id == "anne") {
                    // direct HLS manifest - verify it is really an m3u8, then push
                    val resp = app.get(url, headers = mediaHeaders)
                    if (resp.text.startsWith("#EXTM3U")) {
                        linkCb("Backup V", label, url, null, false, mediaHeaders)
                    }
                    return@runCatching
                }

                // flikhub (berlin/sadie) switched to a Server-Sent-Events stream:
                // GET {base}/movie?id=.. | /tv?id=..&season=..&episode=.. answers
                // lines of JSON {type:"source", source:{source, url}} - one per
                // internal source (verified in the player bundle). The old
                // mode=json&sources=.. endpoints now 403.
                if (id == "berlin" || id == "sadie") {
                    val sseUrl = if (type == "tv")
                        "https://proxy1.flikhub.net/tv?id=$tmdbId&season=$season&episode=$episode"
                    else "https://proxy1.flikhub.net/movie?id=$tmdbId"
                    runCatching {
                        val stream = app.get(sseUrl, headers = jsonHeaders + mapOf("Accept" to "text/event-stream,*/*")).text
                        Regex("\\{\"type\":\"source\"[^\\n]*\\}|\\{\"type\":\"source\",[^}]*\"source\":\\{[^}]*\\}\\}")
                            .findAll(stream).forEach { m ->
                                runCatching {
                                    val ev = JSONObject(m.value).optJSONObject("source") ?: return@runCatching
                                    val sid = ev.optString("source")
                                    if (sid == id) {
                                        val u = ev.optString("url").takeIf { it.isNotBlank() } ?: return@runCatching
                                        linkCb("Backup V", label, u, null, false, mediaHeaders)
                                    }
                                }
                            }
                    }
                    return@runCatching
                }

                val body = app.get(url, headers = jsonHeaders).text
                val json = runCatching { JSONObject(body) }.getOrNull() ?: return@runCatching

                if (id == "jennifer") {
                    // punkflix json: stream.original / stream.hls / stream.remux
                    val stream = json.optJSONObject("stream") ?: return@runCatching
                    listOf("original", "hls", "remux").forEach { k ->
                        val u = stream.optString(k).takeIf { it.isNotBlank() && it != "null" }
                        if (u != null) {
                            linkCb("Backup V", if (k == "remux") "$label Remux" else label, u, null, false, mediaHeaders)
                        }
                    }
                    val subs = json.optJSONArray("subtitles") ?: JSONArray()
                    for (i in 0 until subs.length()) {
                        val s = subs.optJSONObject(i) ?: continue
                        val lang = s.optString("language").takeIf { it.isNotBlank() } ?: "Subtitles"
                        subtitleCb(lang, s.optString("url").takeIf { it.isNotBlank() }, mediaHeaders)
                    }
                } else {
                    // yenime / flikhub proxies: {source: {url}} or {sources: [...]}
                    val direct = json.optJSONObject("source")?.optString("url")
                        ?.takeIf { it.isNotBlank() }
                    if (direct != null) {
                        linkCb("Backup V", label, direct, null, false, mediaHeaders)
                    }
                    val sourcesArr = json.optJSONArray("sources")
                    if (sourcesArr != null) {
                        for (i in 0 until sourcesArr.length()) {
                            val el = sourcesArr.optJSONObject(i) ?: continue
                            val u = el.optString("url").takeIf { it.isNotBlank() } ?: continue
                            val q = el.optString("quality").takeIf { it.isNotBlank() }
                            linkCb("Backup V", label, u, q, el.optString("kind") == "mp4", mediaHeaders)
                        }
                    }
                }
            }
        }
    }

    // ==================== Backup III: vidfast.vc ====================

    /**
     * vidfast hides its streams behind the VFM3 protection layer (ECDH key lease +
     * AES-GCM encrypted sections - too heavy to replicate statically). What works:
     *  - load the embed in a CloudStream WebView and intercept the FIRST m3u8 the
     *    player requests after decrypting (the same trick working vidfast plugins use)
     *  - the subtitles API is open: opensubs.vidfast.vc/search/cached
     * The intercepted stream needs the WebView's exact UA + Referer vidfast.vc.
     */
    suspend fun resolveVidfast(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        // subtitles work without the protection layer
        runCatching {
            val url = "https://opensubs.vidfast.vc/search/cached?tmdbId=$tmdbId&type=$type" +
                if (type == "tv") "&season=$season&episode=$episode" else ""
            val resp = app.get(url, headers = mapOf("User-Agent" to BROWSER_UA)).text
            val arr = JSONArray(resp)
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val label = s.optString("lang") + " " + s.optString("name", "")
                subtitleCb(label.trim(), s.optString("url").takeIf { it.isNotBlank() }, null)
            }
        }

        // video: WebView intercept (the page auto-plays and requests the decrypted m3u8)
        runCatching {
            val pageUrl = if (type == "tv")
                "https://vidfast.vc/tv/$tmdbId/$season/$episode?autoPlay=true"
            else "https://vidfast.vc/movie/$tmdbId?autoPlay=true"
            val intercept = Regex(
                "^(?!.*(?:doubleclick|googlesyndication|adservice|analytics|telemetry|/cdn-cgi/|/_next/|/_protection/|/vf/events))https?://.*\\.m3u8(?:$|\\?|#)",
                RegexOption.IGNORE_CASE
            )
            val req: Request? = try {
                WebViewResolver(
                    interceptUrl = intercept,
                    userAgent = null,
                    useOkhttp = false,
                    timeout = 45_000L
                ).resolveUsingWebView(url = pageUrl, referer = "https://zxcstream.com/").first
            } catch (e: Exception) { null }

            val streamUrl = req?.url?.toString()?.takeIf { it.startsWith("http") } ?: return@runCatching
            val headers = buildMap {
                put("User-Agent", req.header("User-Agent") ?: BROWSER_UA)
                put("Referer", req.header("Referer")?.takeIf { it.isNotBlank() } ?: "https://vidfast.vc/")
                req.header("Cookie")?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            }
            linkCb("Backup III", "Vidfast", streamUrl, null, false, headers)
        }
    }

    // ==================== Backup IV: vaplayer.ru ====================

    /**
     * Full vaplayer chain (every step verified live):
     *  1. GET https://vaplayer.ru/embed/va_src.php?path=/embed/{movie|tv}/{id}[/s/e]
     *     with Referer https://vaplayer.ru/embed/... (403 with the zxcstream referer)
     *     -> {src: https://stellarconductornexus.com/embed_player_va/...?va=token}
     *  2. cst-captcha: create challenge -> solve the slide puzzle by matching the
     *     piece image against the bg (the hole region) -> verify -> verify.php -> pass
     *  3. GET player page + &_cst=pass -> const CONFIG = {..., apiToken: JWT}
     *  4. GET streamdata api ?tmdb=&type=&stream_urls&api_token= -> {data: {stream_urls
     *     (wasm-encrypted), ...}, gen_token, va: {wasm_url}}
     *  5. decrypt stream_urls: wasm module (nonce = first 12 bytes, XOR keystream) -
     *     executed in a WebView because the cipher is a custom wasm routine
     *  6. GET playlist + ?token=gen_token (both JWTs are IP-bound; the whole chain
     *     must run from the same device, which is exactly what the extension does)
     */
    suspend fun resolveVaplayer(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        runCatching {
            val H = mapOf("User-Agent" to BROWSER_UA)
            val embedPath = if (type == "tv") "/embed/tv/$tmdbId/$season/$episode" else "/embed/movie/$tmdbId"
            val referer = "https://vaplayer.ru$embedPath"

            // 1. wrapper -> inner src
            val srcResp = app.get(
                "https://vaplayer.ru/embed/va_src.php?path=" +
                    java.net.URLEncoder.encode(embedPath, "UTF-8"),
                headers = H + mapOf("Referer" to referer)
            ).text
            val src = runCatching { JSONObject(srcResp) }.getOrNull()
                ?.optString("src")?.takeIf { it.isNotBlank() } ?: return@runCatching
            val inner = URL(src)
            val captchaApi = "https://${inner.host}/embed_player_va/captcha/api.php"
            val captchaVerify = "https://${inner.host}/embed_player_va/captcha/verify.php"

            // 2. captcha: up to 5 slide challenges
            var pass: String? = null
            for (attempt in 1..5) {
                val create = app.get(
                    "$captchaApi?action=create&type=slide&_=${System.currentTimeMillis()}",
                    headers = H + mapOf("Referer" to src)
                ).text
                val c = runCatching { JSONObject(create) }.getOrNull() ?: break
                if (c.optBoolean("locked")) {
                    Thread.sleep((c.optInt("retry_after", 5) * 1000).toLong()); continue
                }
                val value = runCatching {
                    solveSlideCaptcha(
                        app.get("https://${inner.host}${c.optString("bg")}", headers = H + mapOf("Referer" to src)).body.bytes(),
                        app.get("https://${inner.host}${c.optString("piece")}", headers = H + mapOf("Referer" to src)).body.bytes(),
                        c.optInt("box"), c.optInt("y"), c.optInt("width"),
                    )
                }.getOrNull() ?: continue
                val vBody = mapOf(
                    "id" to c.optString("id"),
                    "value" to String.format("%.2f", value),
                    "duration" to (900 + (0..700).random()).toString(),
                )
                val vResp = app.post(
                    "$captchaApi?action=verify",
                    data = vBody,
                    headers = H + mapOf(
                        "Referer" to src,
                        "Origin" to "https://${inner.host}",
                        "Content-Type" to "application/x-www-form-urlencoded",
                    )
                ).text
                val vj = runCatching { JSONObject(vResp) }.getOrNull() ?: continue
                if (!vj.optBoolean("success")) {
                    Thread.sleep((vj.optInt("retry_after", 3) * 1000L)); continue
                }
                val pResp = app.post(
                    captchaVerify,
                    data = mapOf("token" to vj.optString("token")),
                    headers = H + mapOf(
                        "Referer" to src,
                        "Origin" to "https://${inner.host}",
                        "Content-Type" to "application/x-www-form-urlencoded",
                    )
                ).text
                val pj = runCatching { JSONObject(pResp) }.getOrNull() ?: continue
                if (pj.optBoolean("success")) { pass = pj.optString("pass"); break }
            }
            if (pass.isNullOrBlank()) return@runCatching

            // 3. player page -> CONFIG.apiToken (fresh, IP-bound to this device)
            val playerUrl = src + (if (src.contains("?")) "&" else "?") + "_cst=" + java.net.URLEncoder.encode(pass, "UTF-8")
            val page = app.get(playerUrl, headers = H + mapOf("Referer" to "https://vaplayer.ru/")).text
            val cfg = Regex("const CONFIG = (\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)
                .find(page)?.groupValues?.get(1)
                ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@runCatching
            val apiToken = cfg.optString("apiToken").takeIf { it.isNotBlank() } ?: return@runCatching
            val dataApi = cfg.optString("streamDataApiUrl").takeIf { it.isNotBlank() }
                ?: "https://streamdata.vaplayer.ru/api.php"

            // 4. streamdata
            val apiUrl = "$dataApi?tmdb=$tmdbId&type=$type" +
                (if (type == "tv") "&season=$season&episode=$episode" else "") +
                "&stream_urls&api_token=" + java.net.URLEncoder.encode(apiToken, "UTF-8")
            val dataResp = app.get(apiUrl, headers = H + mapOf("Accept" to "application/json")).text
            val d = runCatching { JSONObject(dataResp) }.getOrNull() ?: return@runCatching
            if (d.optString("status_code") != "200") return@runCatching
            val data = d.optJSONObject("data") ?: return@runCatching
            val encUrls = data.optString("stream_urls").takeIf { it.isNotBlank() } ?: return@runCatching
            val genToken = d.optString("gen_token").takeIf { it.isNotBlank() } ?: return@runCatching

            // 5. wasm decrypt in a WebView (custom stream cipher inside the module)
            val wasmUrl = d.optJSONObject("va")?.optString("wasm_url")?.takeIf { it.isNotBlank() }
            val streamUrls = runCatching {
                decryptStreamUrls(encUrls, wasmUrl)
            }.getOrNull() ?: return@runCatching

            // 6. playlists with the per-host token
            streamUrls.forEach { u ->
                val full = u + (if (u.contains("?")) "&" else "?") + "token=" + java.net.URLEncoder.encode(genToken, "UTF-8")
                linkCb("Backup IV", "VAPlayer", full, null, false, H)
            }

            // subtitles: vidfast-style opensubs mirror used by the va player
            runCatching {
                val subs = app.get(
                    "https://opensubs.vidfast.vc/search/cached?tmdbId=$tmdbId&type=$type" +
                        (if (type == "tv") "&season=$season&episode=$episode" else ""),
                    headers = H
                ).text
                val arr = JSONArray(subs)
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val label = s.optString("lang") + " " + s.optString("name", "")
                    subtitleCb(label.trim(), s.optString("url").takeIf { it.isNotBlank() }, null)
                }
            }
        }
    }

    /**
     * Solve the cst slide captcha: the bg image has the puzzle hole at some x; the
     * piece image is the cut-out content (black frame around it). We find the x
     * whose region best matches the piece interior under a brightness scale
     * (the hole is drawn dimmed to ~70%), excluding the resting position (x < box).
     * Returns the drag value in bg pixels, or null when no confident match exists.
     */
    private fun solveSlideCaptcha(
        bgBytes: ByteArray, pieceBytes: ByteArray,
        box: Int, y0: Int, width: Int,
    ): Double? {
        if (box <= 0 || y0 < 0) return null
        val bg = BitmapFactory.decodeByteArray(bgBytes, 0, bgBytes.size) ?: return null
        val piece = BitmapFactory.decodeByteArray(pieceBytes, 0, pieceBytes.size) ?: return null

        fun lum(bmp: Bitmap, x: Int, y: Int): Int {
            val p = bmp.getPixel(x, y)
            return ((p shr 16 and 0xff) * 299 + (p shr 8 and 0xff) * 587 + (p and 0xff) * 114) / 1000
        }

        val pw = piece.width; val ph = piece.height
        if (pw < 12 || ph < 12 || width - pw <= box) return null

        // sample grid on the piece interior (skip the ~5px black frame)
        val pts = ArrayList<Pair<Int, Int>>()
        var yy = 5
        while (yy < ph - 5) {
            var xx = 5
            while (xx < pw - 5) {
                pts.add(xx to yy); xx += 2
            }
            yy += 2
        }
        val pv = pts.map { lum(piece, it.first, it.second) }
        val sp = pv.map { it.toDouble() * it }.sum()
        if (sp == 0.0) return null

        var bestX = -1; var bestResid = Double.MAX_VALUE; var bestScale = 0.0
        var x = box // skip the resting-piece zone
        while (x < width - pw) {
            val bv = pts.map { lum(bg, x + it.first, y0 + it.second) }
            val scale = bv.zip(pv).map { it.first.toDouble() * it.second }.sum() / sp
            if (scale in 0.45..1.05) {
                var resid = 0.0
                for (i in bv.indices) resid += kotlin.math.abs(bv[i] - scale * pv[i])
                resid /= bv.size
                if (resid < bestResid) { bestResid = resid; bestX = x; bestScale = scale }
            }
            x++
        }
        if (bestX < 0 || bestResid > 42.0) return null
        return bestX.toDouble()
    }

    /**
     * Decrypt the wasm-encrypted stream_urls. The wasm module exports
     * alloc/decrypt/memory; the base64 blob is nonce(12) || ciphertext, plaintext
     * lands in place. We run the module inside a throwaway WebView via JS:
     * WebAssembly.instantiate(bytes) -> alloc -> decrypt -> read memory.
     */
    private suspend fun decryptStreamUrls(encB64: String, wasmUrl: String?): List<String>? {
        val wasmBytes: ByteArray = wasmUrl
            ?.let { runCatching { app.get(it, headers = mapOf("User-Agent" to BROWSER_UA)).body.bytes() }.getOrNull() }
            ?: return null
        val wasmB64 = android.util.Base64.encodeToString(wasmBytes, android.util.Base64.NO_WRAP)
        // JS snippet: decode the wasm, run decrypt, then navigate to a marker URL
        // carrying the plaintext so the request interceptor can capture it.
        val js = """
            (async () => {
                try {
                    const wasmBytes = Uint8Array.from(atob('$wasmB64'), c => c.charCodeAt(0));
                    const mod = await WebAssembly.instantiate(wasmBytes, {});
                    const ex = mod.instance.exports;
                    const enc = Uint8Array.from(atob('$encB64'), c => c.charCodeAt(0));
                    const ptr = ex.alloc(enc.length);
                    new Uint8Array(ex.memory.buffer, ptr, enc.length).set(enc);
                    const outLen = ex.decrypt(ptr, enc.length);
                    const out = new TextDecoder().decode(new Uint8Array(ex.memory.buffer, ptr + 12, outLen));
                    location.href = 'https://vadec.result/?r=' + encodeURIComponent(out);
                } catch (e) {
                    location.href = 'https://vadec.result/?e=1';
                }
            })();
        """.trimIndent()
        val result = runCatching {
            WebViewResolver(
                interceptUrl = Regex("^https://vadec[.]result/"),
                userAgent = null,
                useOkhttp = true,
                timeout = 25_000L,
                script = js,
            ).resolveUsingWebView(
                url = "https://streamdata.vaplayer.ru/",
                referer = "https://vaplayer.ru/"
            )
        }.getOrNull() ?: return null
        val url = result.first?.url?.toString() ?: return null
        val r = java.net.URI(url).query?.split("&")
            ?.firstOrNull { it.startsWith("r=") }
            ?.removePrefix("r=")
            ?: return null
        return java.net.URLDecoder.decode(r, "UTF-8")
            .split("\n".toRegex())
            .map { it.trim() }
            .filter { it.startsWith("http") }
    }
}
