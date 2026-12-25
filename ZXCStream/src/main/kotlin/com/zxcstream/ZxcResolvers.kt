package com.zxcstream

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import org.json.JSONArray
import org.json.JSONObject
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
 *  - Backup II    : vidbolt.st       - /api/resolve (plain JSON)
 *  - Backup III   : vidfast.vc       - embed page + /_protection manifests (VFM3) - best-effort
 *  - Backup IV    : vaplayer.ru      - va_src.php wrapper + captcha gate - best-effort
 *  - Backup V     : player.cinezo.live - direct HLS + flikhub subtitles
 *
 * The vidstuck engine (Main + Backup I) discovers its internal server list from the
 * embed page's JS chunk, so new internal servers appear without extension updates.
 */
object ZxcResolvers {

    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // The vidstuck/zxcstream.cc backends reject requests without the sec-fetch
    // header set a browser sends (verified live: 401 with UA+Referer alone).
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

    // ==================== crypto ====================

    /**
     * CryptoJS AES.encrypt(msg, passphrase) - OpenSSL "Salted__" format:
     * AES-256-CBC, key+iv from EVP_BytesToKey (MD5 x1). Used for the request
     * signature on both vidstuck ("fuck") and zxcstream.cc ("fToken" field).
     */
    private fun opensslEncrypt(plaintext: String, passphrase: String): String {
        val salt = ByteArray(8).also { java.util.Random(System.nanoTime()).nextBytes(it) }
        val (key, iv) = evpkdf(passphrase.toByteArray(), salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val out = ByteArray(16 + ct.size)
        System.arraycopy("Salted__".toByteArray(), 0, out, 0, 8)
        System.arraycopy(salt, 0, out, 8, 8)
        System.arraycopy(ct, 0, out, 16, ct.size)
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
    }

    private fun evpkdf(passphrase: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val md = MessageDigest.getInstance("MD5")
        val out = ArrayList<ByteArray>()
        var prev = ByteArray(0)
        var d = 0
        while (d < 48) {
            md.reset()
            md.update(prev)
            md.update(passphrase)
            md.update(salt)
            prev = md.digest()
            out.add(prev)
            d += prev.size
        }
        val all = out.flatMap { it.toList() }.toByteArray()
        return all.copyOfRange(0, 32) to all.copyOfRange(32, 48)
    }

    /**
     * Decrypt a links[].link from the vidstuck engine. Two formats (from the
     * player's own _0x434788):
     *  - "v3_" + base64(IV(16) + AES-256-CBC(url, KEY))  - key as raw utf8 bytes
     *  - OpenSSL "Salted__" base64 with the passphrase form
     */
    fun decryptLink(link: String, key: String): String? {
        return runCatching {
            if (link.startsWith("v3_")) {
                val raw = android.util.Base64.decode(link.substring(3), android.util.Base64.DEFAULT)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
                    IvParameterSpec(raw.copyOfRange(0, 16))
                )
                String(cipher.doFinal(raw.copyOfRange(16, raw.size)), Charsets.UTF_8)
            } else {
                val raw = android.util.Base64.decode(link, android.util.Base64.DEFAULT)
                if (raw.size < 32 || !String(raw.copyOfRange(0, 8)).contentEquals("Salted__")) return null
                val (k, iv) = evpkdf(key.toByteArray(), raw.copyOfRange(8, 16))
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv))
                String(cipher.doFinal(raw.copyOfRange(16, raw.size)), Charsets.UTF_8)
            }
        }.getOrNull()
    }

    // ==================== vidstuck engine (Main Server + Backup I) ====================

    enum class VidstuckFlavor { MAIN, BACKUP1 }

    /** Obfuscated request field names, decoded from the players' JS chunks. */
    private object Fields {
        // vidstuck.cc (main) - live-captured + decoded
        val main = mapOf(
            "id" to "a8f31c9e72d64b05f3a3b1",
            "mediaType" to "2e484503e19d234a337b548c610",
            "path" to "c8a35f7e2f3a3c6e73429d5310",
            "ts" to "7c4e91b2d8f53603ae18f306",
            "token" to "e2a76d4c91b3840dc523b8406",
            "title" to "9f3b72d1c6e53029e43c6583f20",
            "year" to "b6d28f41a947034926b310",
            "date" to "a4d821e79f246c8154e720",
            "season" to "3e8a51d3cf44e5f7293c410",
            "episode" to "f1c74b92881f5a729b640d",
            "imdbId" to "6d2f9153ea334d1f82e3745c10",
            "sig" to "fuck",
        )
        // zxcstream.cc (backup 1) - live-captured + decoded (FIELD_MAP)
        val backup1 = mapOf(
            "id" to "a8f31c9e72d64b05f341a3ecb310",
            "mediaType" to "2b7e4683433503e19d234a337b548c610",
            "path" to "c8a35f719e20f134a3c6e73429d5310",
            "ts" to "7c4e91b2d8f5360343ae671285f306",
            "token" to "e2a76d4c91b343843506d9c523b8406",
            "title" to "9f3b72d1c6e8534032b9e43c6583f20",
            "year" to "b6d28f41a94c370e3c34a926b310",
            "season" to "3e8a51d3cf44e5f7293c410",
            "episode" to "f1c74b3492a806831f5a729b640d",
            "imdbId" to "6d2f91ac534e7ba6334d1f82e3745c10",
            "date" to "a4d82f61eb7d93af246c8154e720",
            "sig" to "d5b92e71a4c3348306e9263384c20", // FIELD_MAP.fToken
        )
    }

    /** Internal servers known today; the embed page scan adds whatever new ones appear. */
    private val knownServers = listOf(
        "orion", "daedalus", "andromeda", "ursa", "atlas", "aquarius", "milkyway"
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
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        val f = if (flavor == VidstuckFlavor.MAIN) Fields.main else Fields.backup1
        val key = if (flavor == VidstuckFlavor.MAIN) MAIN_KEY else BACKUP1_KEY
        val headers = xhrHeaders(base)
        val isTv = type == "tv"

        // --- metadata the servers call needs (from the site's own proxy, no auth) ---
        val det = runCatching {
            app.get(
                "https://zxcstream.com/database/details/$type/$tmdbId?language=en-US",
                headers = mapOf("User-Agent" to BROWSER_UA)
            ).text
        }.getOrNull()
        val detJson = det?.let { runCatching { JSONObject(it) }.getOrNull() }
        val title = detJson?.optString("title").takeUnless { it.isNullOrBlank() }
            ?: detJson?.optString("name").takeUnless { it.isNullOrBlank() } ?: ""
        val date = detJson?.optString("release_date").takeUnless { it.isNullOrBlank() }
            ?: detJson?.optString("first_air_date").takeUnless { it.isNullOrBlank() } ?: ""
        val year = date.take(4)
        val imdbId = detJson?.optString("imdb_id").takeUnless { it.isNullOrBlank() } ?: ""

        // --- internal server list: embed page script names + known fallback ---
        val servers = discoverServers(base, flavor, type, tmdbId, season, episode)

        // --- one token per internal server ---
        for (server in servers) {
            runCatching {
                // signature payload: {"id":"<id>","media_type":"movie","path":"orion"}
                // tv adds "season":<int>,"episode":<int>  (ints, verified live)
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
                val tokenResp = app.post(tokenUrl, json = body.stringMap(), headers = headers).text
                val tok = JSONObject(tokenResp)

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
                if (imdbId.isNotBlank()) q[f["imdbId"]!!] = imdbId

                val listPath = if (flavor == VidstuckFlavor.MAIN)
                    "/backend/servers/" else "/backend_/sources/"
                val listUrl = base + listPath + server + "?" + q.entries.joinToString("&") {
                    java.net.URLEncoder.encode(it.key, "UTF-8") + "=" +
                        java.net.URLEncoder.encode(it.value, "UTF-8")
                }
                val resp = JSONObject(app.get(listUrl, headers = headers).text)
                if (!resp.optBoolean("success", false)) return@runCatching

                val links = resp.optJSONArray("links") ?: return@runCatching
                for (i in 0 until links.length()) {
                    val l = links.optJSONObject(i) ?: continue
                    val enc = l.optString("link").takeIf { it.isNotBlank() } ?: continue
                    val url = decryptLink(enc, key) ?: continue
                    val resolution = l.optInt("resolution", 0)
                    val quality = if (resolution > 0) "${resolution}p" else null
                    val isMp4 = l.optString("type") == "mp4"
                    val abs = absolutize(url, base)
                    // edge links (atlas/aquarius on main) are same-origin proxies;
                    // the CDN urls are signed - they play without any referer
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
            val html = app.get(base + embedPath, headers = mapOf("User-Agent" to BROWSER_UA)).text
            // script src list -> fetch the player chunk and pull server ids out of
            // the /backend/servers/<name> (or /backend_/sources/<name>) string table
            val scripts = Regex("src=\"(/_next/[^\"]+\\.js)\"").findAll(html).map { it.groupValues[1] }.toList()
            val pattern = if (flavor == VidstuckFlavor.MAIN)
                "/backend/servers/([a-z0-9]+)" else "/backend_/sources/([a-z0-9]+)"
            for (src in scripts.take(25)) {
                runCatching {
                    val js = app.get(base + src, headers = mapOf("User-Agent" to BROWSER_UA)).text
                    Regex(pattern).findAll(js).forEach { m ->
                        val name = m.groupValues[1]
                        if (name !in found) found.add(name)
                    }
                }
            }
        }
        // known list first so ordering stays stable; discovered unknowns appended
        val ordered = knownServers.filter { it !in found || true }.toMutableList()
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
     *    window.__vbTok="<timestamp>.<random>" and window.__VB__.servers (7 servers).
     * 2. GET /api/resolve?type=&id=&hevc=0[&season=&episode=] with the x-vb-token
     *    header -> {stream: {server, sources: [{url, kind, quality, language}],
     *    subtitles: [{label, url}]}}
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
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Referer" to "https://zxcstream.com/",
                )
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

    // ==================== Backup III: vidfast.vc (best effort) ====================

    /**
     * vidfast hides its manifests behind a bot-protection layer
     * (/_protection/v3/{sess}/{id}/manifest.vfm - custom binary VFM3 format)
     * and 403s non-browser clients. What IS statically reachable:
     *  - the subtitles API: opensubs.vidfast.vc/search/cached?tmdbId=&type=
     */
    suspend fun resolveVidfast(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        subtitleCb: suspend (label: String?, url: String?, headers: Map<String, String>?) -> Unit,
        linkCb: suspend (server: String, label: String, url: String?, quality: String?, isMp4: Boolean, headers: Map<String, String>?) -> Unit,
    ) {
        runCatching {
            // subtitles work without the protection layer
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
    }

    // ==================== Backup IV: vaplayer.ru (best effort) ====================

    /**
     * vaplayer wraps the real player behind /embed/va_src.php + a captcha gate
     * (slide + rotate). The va_src endpoint itself is open and returns the inner
     * embed url; we try it directly - when the inner player serves the video
     * without the captcha pass (the pass is only appended as &_cst=), links work.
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
            val headers = mapOf(
                "User-Agent" to BROWSER_UA,
                "Referer" to "https://vaplayer.ru/",
            )
            val embedPath = if (type == "tv")
                "/embed/tv/$tmdbId/$season/$episode" else "/embed/movie/$tmdbId"
            // step 1: wrapper -> inner src
            val srcResp = app.get(
                "https://vaplayer.ru/embed/va_src.php?path=$embedPath",
                headers = headers
            ).text
            val inner = runCatching { JSONObject(srcResp) }.getOrNull()
                ?.optString("src")?.takeIf { it.isNotBlank() } ?: return@runCatching
            // step 2: load the inner player page and pull the JWPlayer setup source
            val page = app.get(inner, headers = headers + mapOf("Referer" to "https://vaplayer.ru/")).text
            Regex("https://[a-z0-9.-]+/(?:resource|vd|res)/[^\"'\\\\\\s]+\\.mp4[^\"'\\\\\\s]*")
                .find(page)?.groupValues?.firstOrNull()?.let { mp4 ->
                    linkCb(
                        "Backup IV", "VAPlayer", mp4, null, true,
                        mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://vaplayer.ru/")
                    )
                }
            Regex("https://[a-z0-9.-]+/[^\"'\\\\\\s]+master\\.m3u8[^\"'\\\\\\s]*")
                .find(page)?.groupValues?.firstOrNull()?.let { m3u8 ->
                    linkCb(
                        "Backup IV", "VAPlayer HLS", m3u8, null, false,
                        mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://vaplayer.ru/")
                    )
                }
        }
    }
}
