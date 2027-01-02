package com.moviebox

import android.content.SharedPreferences
import android.net.Uri
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.base64Encode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// ===================== Gateway HTTP =====================
// The MovieBox gateway is an edge that is picky about the exact request it serves. CloudStream's
// shared `app` client merges its own default user-agent, cookie jar, cache and DNS choices into
// every call, so the extension talks to the gateway with its own bare OkHttp client - exactly
// what the app's own gateway does. (Media/CDN URLs stay untouched; this is for API calls only.)
internal object MbHttp {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    /** One answered call: httpCode, response headers (lowercase names), body. */
    class Resp(val code: Int, val headers: Map<String, String>, val body: String)

    /** Blocking OkHttp call on the IO dispatcher; response headers kept (x-user harvest). */
    suspend fun callFull(url: String, method: String, headers: Map<String, String>, body: String?): Resp =
        withContext(Dispatchers.IO) {
            val b = Request.Builder().url(url)
            headers.forEach { (k, v) -> b.header(k, v) }
            if (body != null) b.post(body.toRequestBody("application/json".toMediaType())) else b.get()
            client.newCall(b.build()).execute().use { res ->
                val h = HashMap<String, String>()
                for (n in res.headers.names()) h[n.lowercase(Locale.ROOT)] = res.headers[n] ?: ""
                Resp(res.code, h, res.body?.string() ?: "")
            }
        }

    /** Blocking OkHttp call on the IO dispatcher; returns (httpCode, body). */
    suspend fun call(url: String, method: String, headers: Map<String, String>, body: String?): Pair<Int, String> {
        val r = callFull(url, method, headers, body)
        return r.code to r.body
    }
}

// ===================== API client =====================
// Mirrors the MovieBox 4.0.04.1127.03 app gateway: visitor-login bearer token, HmacMD5 "|2|"
// signatures, minimal x-client-info, withheld address (x-forwarded-for: unknown) and a
// CloudFront-Viewer-Address "profile" (an IP in NL/DE/ES/BD) that the server uses as the
// client region for link endpoints (play-info/v2, resource/v2, resource-position/v2).
// Without a working profile those endpoints answer with a throttled 15-minute preview
// or 23-second notice instead of the real streams (Indian addresses are throttled now).
object MovieBoxApi {
    val HOST_POOL = listOf(
        "https://api3.aoneroom.com",
        "https://api4.aoneroom.com",
        "https://api4sg.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api6.aoneroom.com",
        "https://api7.aoneroom.com",
        "https://apig.inmoviebox.com",
    )
    const val HOST_KEY = "moviebox_host"
    private const val TOKEN_KEY = "moviebox_bearer_token_v5"
    const val BFF = "/wefeed-mobile-bff"

    var sharedPref: SharedPreferences? = null
    val mapper = jacksonObjectMapper()

    private val secretKey = base64DecodeArray(
        String(base64DecodeArray("NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="))
    )
    private val deviceId: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val gaid: String = java.util.UUID.randomUUID().toString()
    // APK certificate stamp (x-client-build): the server accepts any valid-looking stamp.
    private const val CERT_SHA256 = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410"
    private const val BUILD_SALT = "oneroom"

    // CloudFront viewer profiles (network prefixes of the countries the app's patch uses).
    // The :443 suffix matches how CloudFront reports the viewer address.
    private val VIEWER_NETWORKS = linkedMapOf(
        "NL" to "145.112.0", "DE" to "53.128.0", "ES" to "83.48.0", "BD" to "114.130.128",
    )
    private val viewerHost: Int = SecureRandom().nextInt(254) + 1
    fun viewerAddress(country: String): String? =
        VIEWER_NETWORKS[country]?.let { "$it.$viewerHost:443" }

    private val tokens = java.util.concurrent.ConcurrentHashMap<String, String>()

    val preferredHost: String
        get() = sharedPref?.getString(HOST_KEY, HOST_POOL[0])?.takeIf { it in HOST_POOL } ?: HOST_POOL[0]

    /** The last host that answered real data goes first (the app's answeringHost/cooldown behaviour). */
    @Volatile private var answeringHost: String? = null

    private fun hostOrder(): List<String> {
        val first = listOfNotNull(answeringHost, preferredHost).distinct()
        return first + HOST_POOL.filter { it !in first }
    }

    // ---------- signing (GatewaySignature of the app) ----------
    private fun md5(input: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(input).joinToString("") { "%02x".format(it) }

    private fun clientToken(ts: Long): String = "$ts,${md5(ts.toString().reversed().toByteArray())}"

    private fun buildTag(tsMillis: Long): String {
        val stamp = "${tsMillis / 1000}${"%06d".format((tsMillis % 1000) * 1000)}${SecureRandom().nextInt(1000)}"
        return "$stamp.${md5("$CERT_SHA256$BUILD_SALT$stamp".toByteArray(Charsets.UTF_8))}"
    }

    /** The app signs the path with the query sorted by key, values as sent. */
    private fun canonicalPath(path: String): String {
        val i = path.indexOf('?')
        if (i < 0) return path
        val params = path.substring(i + 1).split("&").filter { it.isNotEmpty() }
            .sortedBy { it.substringBefore('=') }
        return path.substring(0, i + 1) + params.joinToString("&")
    }

    private fun signature(method: String, path: String, body: String?, ts: Long): String {
        val bytes = body?.toByteArray(Charsets.UTF_8)
        val canonical = "${method.uppercase()}\napplication/json\napplication/json\n${bytes?.size ?: ""}\n$ts\n${bytes?.let { md5(it) } ?: ""}\n${canonicalPath(path)}"
        val mac = Mac.getInstance("HmacMD5").apply { init(SecretKeySpec(secretKey, "HmacMD5")) }
        return "$ts|2|${base64Encode(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)))}"
    }

    /** URL -> "/path?query" (the signature is over the path, never the host). */
    private fun pathOf(url: String): String = "/" + url.substringAfter("://").substringAfter("/", "")

    private fun headers(method: String, url: String, body: String?, token: String?, viewer: String?): Map<String, String> {
        val ts = System.currentTimeMillis()
        val build = buildTag(ts)
        val h = mutableMapOf(
            "user-agent" to APP_USER_AGENT,
            "accept" to "application/json",
            "content-type" to "application/json",
            "x-client-token" to clientToken(ts),
            "x-tr-signature" to signature(if (body == null) "GET" else "POST", pathOf(url), body, ts),
            "x-client-build" to build,
            "x-client-info" to """{"device_id":"$deviceId","os_version":"13","gaid":"$gaid","package_name":"com.community.oneroom","version_code":50020134,"sp_code":"","X-Client-Build":"$build"}""",
            "x-client-status" to "0",
            // The gateway only serves real streams to an address it cannot place; the region
            // comes from CloudFront-Viewer-Address instead (see viewerAddress).
            "x-forwarded-for" to "unknown",
        )
        viewer?.let { v -> viewerAddress(v)?.let { h["CloudFront-Viewer-Address"] = it } }
        if (!token.isNullOrBlank()) h["Authorization"] = "Bearer $token"
        return h
    }

    // ---------- token (visitor-login primary, x-user harvest fallback) ----------
    private fun jwtExpiry(token: String): Long = try {
        val part = token.split(".")[1].replace('-', '+').replace('_', '/')
        val padded = part + "=".repeat((4 - part.length % 4) % 4)
        mapper.readTree(String(base64DecodeArray(padded)))["exp"]?.asLong() ?: 0L
    } catch (_: Exception) { 0L }

    private fun isValid(token: String?): Boolean =
        !token.isNullOrBlank() && jwtExpiry(token) > System.currentTimeMillis() / 1000 + 3600

    private fun cacheToken(host: String, token: String?): String? {
        if (token == null || !isValid(token)) return null
        tokens[host] = token
        if (host == preferredHost) sharedPref?.edit()?.putString(TOKEN_KEY, token)?.apply()
        return token
    }

    /** POST /wefeed-mobile-bff/user-api/visitor-login with body {} -> data.token (~90 days). */
    private suspend fun visitorLogin(host: String): String? = try {
        val path = "$BFF/user-api/visitor-login"
        val (code, text) = MbHttp.call("$host$path", "POST", headers("POST", "$host$path", "{}", null, null), "{}")
        if (code == 200) runCatching { mapper.readTree(text)["data"]?.get("token")?.asText() }.getOrNull() else null
    } catch (_: Exception) { null }

    /**
     * Fallback for a host that refuses visitor-login: the tokenless home feed (tab-operating)
     * still answers a valid visitor JWT in its x-user response header - the pre-4.0.04 harvest.
     * Two independent token sources mean a login-only outage never blanks the details page.
     */
    private suspend fun harvestToken(host: String): String? = try {
        val path = "$BFF/tab-operating?page=1&tabId=0&version="
        val res = MbHttp.callFull("$host$path", "GET", headers("GET", "$host$path", null, null, null), null)
        res.headers["x-user"]?.let { x -> runCatching { mapper.readTree(x)["token"]?.asText() }.getOrNull() }
    } catch (_: Exception) { null }

    /** Token of a host: cache -> visitor-login -> x-user harvest; cached for either source. */
    private suspend fun tokenFor(host: String): String? {
        tokens[host]?.takeIf { isValid(it) }?.let { return it }
        if (host == preferredHost) {
            sharedPref?.getString(TOKEN_KEY, null)?.takeIf { isValid(it) }?.let { tokens[host] = it; return it }
        }
        return cacheToken(host, visitorLogin(host) ?: harvestToken(host))
    }

    private fun clearToken(host: String) {
        tokens.remove(host)
        if (host == preferredHost) sharedPref?.edit()?.remove(TOKEN_KEY)?.apply()
    }

    // ---------- requests (host failover + token refresh + viewer profile) ----------
    // subject-api/get answers 401 without a visitor token, so details live and die by the token
    // flow. A rejected/expired token never kills the call: the same host gets one fresh-token
    // retry, and every refusal (401/441/403/440/5xx/network error) simply moves to the next host.
    // A 200 with null data from subject-api/get also moves on - one host can have no record
    // while another still serves it.
    private suspend fun request(path: String, body: String?, auth: Boolean, viewer: String? = null): JsonNode? {
        val method = if (body == null) "GET" else "POST"
        for (attempt in 0..1) {
            for (host in hostOrder()) {
                val url = host + path
                try {
                    val token = if (auth) tokenFor(host) else null
                    var answer = MbHttp.call(url, method, headers(method, url, body, token, viewer), body)
                    if (answer.first == 401 || answer.first == 441) {
                        clearToken(host)
                        val fresh = if (auth) tokenFor(host) else null
                        if (fresh != null && fresh != token) {
                            answer = MbHttp.call(url, method, headers(method, url, body, fresh, viewer), body)
                        }
                    }
                    val (code, text) = answer
                    if (code == 401 || code == 441 || code == 403 || code == 429 || code == 440 || code >= 500) continue
                    val root = mapper.readTree(text)
                    val rc = root["code"]?.asInt() ?: 0
                    if (rc == 401 || rc == 441) { clearToken(host); continue }
                    val data = root["data"]
                    if (data == null || data.isNull) {
                        if (body == null && path.contains("subject-api/get")) continue
                        return null
                    }
                    answeringHost = host
                    return data
                } catch (_: Exception) { continue }
            }
        }
        return null
    }

    suspend fun get(path: String, auth: Boolean = true, viewer: String? = null): JsonNode? = request(path, null, auth, viewer)
    suspend fun post(path: String, body: Any, auth: Boolean = true): JsonNode? =
        request(path, mapper.writeValueAsString(body), auth)

    // ---------- endpoints ----------
    suspend fun rankingList(tabId: String, category: String, page: Int, perPage: Int = 20) =
        get("$BFF/tab/ranking-list?tabId=$tabId&categoryType=$category&page=$page&perPage=$perPage")

    suspend fun genreTop(type: String, page: Int, perPage: Int = 20) =
        post("$BFF/subject-api/genre-top", mapOf("type" to type, "page" to page, "perPage" to perPage))

    /** tabId=MovieTV: only movies/series, 20 per page, real pager.hasMore (the "All" tab repeats one page of 10). */
    suspend fun search(keyword: String, page: Int) =
        post("$BFF/subject-api/search/v2", mapOf("page" to page, "perPage" to 20, "keyword" to keyword, "tabId" to "MovieTV"))

    suspend fun subject(id: String) = get("$BFF/subject-api/get?subjectId=$id")
    suspend fun seasonInfo(id: String) = get("$BFF/subject-api/season-info?subjectId=$id")

    /** Legacy list (v1): still used for episode titles only. */
    suspend fun resourceList(id: String, se: Int, ep: Int, page: Int, perPage: Int, resolution: Int) =
        get("$BFF/subject-api/resource?subjectId=$id&se=$se&ep=$ep&page=$page&perPage=$perPage&all=0&pagerMode=0&resolution=$resolution")

    /** Direct-file rows of one episode; every height when resolution=0, plus collectionResolutions. */
    suspend fun resourceV2(id: String, se: Int, ep: Int, resolution: Int, viewer: String?) =
        get("$BFF/subject-api/resource/v2?subjectId=$id&page=1&perPage=8&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution=$resolution&se=$se&epFrom=$ep&epTo=$ep", viewer = viewer)

    /** Real signed link of a row (the list itself can answer with an empty placeholder). */
    suspend fun resourcePositionV2(id: String, resourceId: String, viewer: String?) =
        get("$BFF/subject-api/resource-position/v2?subjectId=$id&resourceId=$resourceId&failUrl=x&failCode=404&resourceNum=0", viewer = viewer)

    suspend fun playInfoV2(id: String, se: Int, ep: Int, viewer: String?) =
        get("$BFF/subject-api/play-info/v2?subjectId=$id&se=$se&ep=$ep&isVip=true", viewer = viewer)

    suspend fun streamCaptions(id: String, streamId: String) =
        get("$BFF/subject-api/get-stream-captions?subjectId=$id&streamId=$streamId")

    suspend fun extCaptions(id: String, resourceId: String, episode: Int) =
        get("$BFF/subject-api/get-ext-captions?subjectId=$id&resourceId=$resourceId&episode=$episode")

    suspend fun recommendations(id: String, kind: String) =
        post("$BFF/subject-api/$kind", mapOf("subjectId" to id, "page" to 1, "perPage" to 12))

    /**
     * One loadLinks call: keeps the CloudFront-Viewer-Address profile that returned real
     * streams and tries the others only while the answers stay throttled/withheld.
     */
    class LinkSession {
        private var viewer: String? = null

        private fun order(): List<String?> =
            listOfNotNull(viewer) + listOf("NL", "DE", "ES", "BD").filter { it != viewer }

        /** First profile whose answer passes [good]; the winning profile is reused afterwards. */
        suspend fun <T> find(call: suspend (String?) -> T?, good: (T?) -> Boolean): T? {
            for (v in order()) {
                val answer = runCatching { call(v) }.getOrNull()
                if (good(answer)) { viewer = v; return answer }
            }
            return null
        }
    }
}

// ===================== Website API (h5) =====================
// Same catalog as the app; detail lists every dub (the app hides some by region).
object MovieBoxWeb {
    private const val API = "https://h5-api.aoneroom.com/wefeed-h5api-bff"
    private val OLD_HOSTS = listOf("https://fmoviesunblocked.net", "https://h5.aoneroom.com")
    const val SITE = "https://fmoviesunblocked.net"
    const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    /** Referer the site's own player page sends; without it play/download say hasResource=false. */
    fun playPage(sid: String, detailPath: String) =
        "$SITE/spa/videoPlayPage/movies/$detailPath?id=$sid&type=/movie/detail"

    private suspend fun getJson(url: String, referer: String): JsonNode? = try {
        val res = app.get(url, headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json",
            "Referer" to referer,
            "Origin" to SITE,
            "X-Client-Info" to "{\"timezone\":\"Asia/Dhaka\"}",
        ))
        MovieBoxApi.mapper.readTree(res.text)?.takeIf { it["code"]?.asInt() == 0 }?.get("data")
    } catch (_: Exception) { null }

    /** subject (with dubs: subjectId, lanName, lanCode, original, type, detailPath) */
    suspend fun subject(id: String): JsonNode? = getJson("$API/detail?subjectId=$id", "$SITE/")?.get("subject")

    /** DASH (.mpd, hevc) list: only returned when streamSignType=1 is sent. Items carry url, resolutions, signCookie. */
    suspend fun dash(sid: String, detailPath: String, se: Int, ep: Int): List<JsonNode> =
        getJson(
            "$API/subject/play?subjectId=$sid&se=$se&ep=$ep&detailPath=$detailPath" +
                    "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1",
            playPage(sid, detailPath)
        )?.get("dash")?.toList() ?: emptyList()

    /** play + download responses for one episode (streams/hls/dash/downloads/captions). */
    suspend fun media(sid: String, detailPath: String, se: Int, ep: Int): List<JsonNode> {
        val ref = playPage(sid, detailPath)
        val q = "subjectId=$sid&se=$se&ep=$ep&detailPath=$detailPath"
        val out = listOfNotNull(getJson("$API/subject/play?$q", ref), getJson("$API/subject/download?$q", ref))
            .filter { it["hasResource"]?.asBoolean() != false }
        if (out.isNotEmpty()) return out
        for (host in OLD_HOSTS) {
            val old = listOfNotNull(
                getJson("$host/wefeed-h5-bff/web/subject/play?subjectId=$sid&se=$se&ep=$ep", ref),
                getJson("$host/wefeed-h5-bff/web/subject/download?subjectId=$sid&se=$se&ep=$ep", ref),
            ).filter { it["hasResource"]?.asBoolean() != false }
            if (old.isNotEmpty()) return old
        }
        return emptyList()
    }
}

// ===================== TV app API (MovieBox TV) =====================
// tv.aoneroom.com: real MP4 (bcdnt) + DASH/HLS (sbcdn, Edge-Cache signCookie). No dubs list: call it with app dub IDs.
// Signed exactly like the mobile gateway (the TV app 4.0.04 does the same): "|2|" signatures,
// minimal client info, visitor-login token. No viewer profile needed: the TV BFF answers
// full-length files to the plain withheld address.
object MovieBoxTv {
    private const val BASE = "https://tv.aoneroom.com"
    private const val BFF = "/wefeed-tv-bff"
    private const val TOKEN_KEY = "moviebox_tv_token_v2"
    const val UA = "okhttp/4.12.0"

    private val secretKey = base64DecodeArray(
        String(base64DecodeArray("NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="))
    )
    private val deviceId: String = ByteArray(8).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val gaid: String = java.util.UUID.randomUUID().toString()
    @Volatile private var token: String? = null

    private fun md5(input: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(input).joinToString("") { "%02x".format(it) }

    private fun buildTag(ts: Long): String {
        val stamp = "${ts / 1000}${"%06d".format((ts % 1000) * 1000)}${SecureRandom().nextInt(1000)}"
        return "$stamp.${md5("03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410oneroom$stamp".toByteArray(Charsets.UTF_8))}"
    }

    private fun headers(method: String, path: String, body: String?, tok: String?): Map<String, String> {
        val ts = System.currentTimeMillis()
        val bytes = body?.toByteArray(Charsets.UTF_8)
        val canonical = "$method\napplication/json\napplication/json\n${bytes?.size ?: ""}\n$ts\n${bytes?.let { md5(it) } ?: ""}\n$path"
        val mac = Mac.getInstance("HmacMD5").apply { init(SecretKeySpec(secretKey, "HmacMD5")) }
        val build = buildTag(ts)
        val h = mutableMapOf(
            "User-Agent" to UA,
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "x-tr-signature" to "$ts|2|${base64Encode(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)))}",
            "X-Client-Token" to "$ts,${md5(ts.toString().reversed().toByteArray())}",
            "X-Client-Build" to build,
            "X-Client-Info" to """{"device_id":"$deviceId","os_version":"13","gaid":"$gaid","package_name":"com.community.mbox.tv","version_code":50040023,"X-Client-Build":"$build"}""",
            "X-Client-Status" to "0",
            "x-forwarded-for" to "unknown",
        )
        tok?.let { h["Authorization"] = "Bearer $it" }
        return h
    }

    private fun jwtExpiry(t: String): Long = try {
        val part = t.split(".")[1].replace('-', '+').replace('_', '/')
        val padded = part + "=".repeat((4 - part.length % 4) % 4)
        MovieBoxApi.mapper.readTree(String(base64DecodeArray(padded)))["exp"]?.asLong() ?: 0L
    } catch (_: Exception) { 0L }

    private fun isValid(t: String?) = !t.isNullOrBlank() && jwtExpiry(t) > System.currentTimeMillis() / 1000 + 3600

    /** Visitor login: anonymous JWT (~90 days), cached. */
    private suspend fun login(force: Boolean = false): String? {
        if (!force) {
            if (isValid(token)) return token
            MovieBoxApi.sharedPref?.getString(TOKEN_KEY, null)?.takeIf { isValid(it) }?.let { token = it; return it }
        }
        token = null
        return try {
            val path = "$BFF/user/visitor-login"
            val (code, text) = MbHttp.call("$BASE$path", "POST", headers("POST", path, "{}", null), "{}")
            if (code == 200) {
                val t = MovieBoxApi.mapper.readTree(text)["data"]?.get("token")?.asText()
                if (!t.isNullOrBlank() && isValid(t)) {
                    token = t
                    MovieBoxApi.sharedPref?.edit()?.putString(TOKEN_KEY, t)?.apply()
                }
            }
            token
        } catch (_: Exception) { null }
    }

    private suspend fun get(path: String): JsonNode? {
        for (attempt in 0..1) {
            login(force = attempt == 1) ?: return null
            try {
                val (code, text) = MbHttp.call("$BASE$path", "GET", headers("GET", path, null, token), null)
                val root = MovieBoxApi.mapper.readTree(text)
                val rc = root["code"]?.asInt() ?: 0
                if (code == 401 || code == 441 || rc == 401 || rc == 441) continue
                return root["data"]
            } catch (_: Exception) { return null }
        }
        return null
    }

    /** resources[] = MP4 (resolution, url); streams[] = DASH / HLS with signCookie. */
    suspend fun playInfo(sid: String, se: Int, ep: Int): JsonNode? =
        get("$BFF/subject/play-info/v2?subjectId=$sid&se=$se&ep=$ep")
}

// ===================== Helpers =====================
object MovieBoxUtils {
    /** 23-second "Update now" clip the API returns instead of the real video, and /preview/ 15-minute sample manifests. */
    fun isPlaceholder(url: String?, durationSec: Int? = null): Boolean =
        url.isNullOrBlank() || url.contains("macdn.aoneroom.com/other/") ||
                url.contains("/preview/") ||
                (durationSec != null && durationSec in 1..60)

    private val special = mapOf("esla" to "Spanish (LA)", "ptbr" to "Portuguese (BR)")

    /** lanName exactly as the JSON has it ("English dub", "Arabic sub"); original audio -> "Japanese (Original)". */
    fun languageName(lanName: String?, lanCode: String?, original: Boolean, title: String?): String {
        val code = lanCode?.trim()?.lowercase().orEmpty()
        if (original || lanName.isNullOrBlank() || lanName.startsWith("Original", true)) {
            val fromCode = special[code]
                ?: if (code.isNotBlank()) Locale(code).getDisplayLanguage(Locale.ENGLISH).takeIf { !it.equals(code, true) } else null
            if (!fromCode.isNullOrBlank()) return "$fromCode (Original)"
            return lanName?.takeIf { it.isNotBlank() } ?: bracketLanguage(title) ?: "Original"
        }
        return lanName.trim()
    }

    fun bracketLanguage(title: String?): String? =
        title?.let { Regex("""\[([^\]]+)]""").find(it)?.groupValues?.get(1)?.trim() }?.takeIf { it.isNotBlank() }

    /** Search-only title: drops every [..] and (..) part, e.g. "Chained Soldier [Hindi]" / "(Hindi)" -> "Chained Soldier". */
    fun cleanTitle(title: String): String =
        title.replace(Regex("""\[[^\]]*]|\([^)]*\)"""), " ").replace(Regex("""\s+"""), " ").trim().ifBlank { title }

    fun durationMinutes(duration: String?, seconds: Int?): Int? {
        duration?.let { d ->
            val h = Regex("""(\d+)\s*h""").find(d)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val m = Regex("""(\d+)\s*m""").find(d)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (h + m > 0) return h * 60 + m
        }
        return seconds?.takeIf { it > 0 }?.let { it / 60 }
    }
}

// ===================== TMDB =====================
/**
 * Backdrop and title logo from TMDB, same rules as CastleTmdb:
 * search the cleaned title (only for searching; the app keeps the real title), name + year first, then name only,
 * series in TMDB tv, movies in TMDB movie.
 * Only a result whose name is exactly the cleaned title (case ignored) is accepted.
 * Among those, the release year must match (exact, then one year either side);
 * if no year fits but there is just one exact-name result, that one is used.
 * No exact-name result means nothing is taken from TMDB.
 */
object MovieBoxTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    suspend fun artwork(rawTitle: String, year: Int?, isMovie: Boolean): Pair<String?, String?> {
        val title = MovieBoxUtils.cleanTitle(rawTitle)
        val kind = if (isMovie) "movie" else "tv"
        return try {
            val t = norm(title)
            fun JsonNode.year() = (this["release_date"] ?: this["first_air_date"])?.asText()?.take(4)?.toIntOrNull()
            // Exact-name results of one search; name is always matched, with or without the year
            suspend fun exactResults(extra: String) = MovieBoxApi.mapper.readTree(
                app.get("$API/search/$kind?api_key=$KEY&query=${Uri.encode(title)}$extra").text
            )["results"]?.filter { r ->
                r["id"]?.asInt() != null &&
                    listOf("title", "name", "original_title", "original_name").any { norm(r[it]?.asText()) == t }
            }.orEmpty()
            // Name + year first, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return null to null

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return null to null

            val images = MovieBoxApi.mapper.readTree(
                app.get("$API/$kind/${match["id"].asInt()}/images?api_key=$KEY").text
            )
            fun JsonNode.path() = this["file_path"]?.asText()?.takeIf { it.isNotBlank() && !it.endsWith(".svg", true) }
            fun JsonNode.lang() = this["iso_639_1"]?.takeIf { !it.isNull }?.asText()
            fun pick(list: JsonNode?, order: List<String?>): String? {
                val items = list?.filter { it.path() != null }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.lang() == l } } ?: items.firstOrNull())
                    ?.path()?.let { "$IMG$it" }
            }
            // All languages fetched. Backdrop: none, en, hi, bn, else the first one. Logo: en, none, hi, bn, else the first one. Never svg.
            pick(images["backdrops"], listOf(null, "en", "hi", "bn")) to pick(images["logos"], listOf("en", null, "hi", "bn"))
        } catch (_: Exception) { null to null }
    }
}

// ===================== Episode metadata (Cinemeta) =====================
data class EpisodeMeta(val title: String?, val description: String?, val thumbnail: String?, val aired: String?)

object Cinemeta {
    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    suspend fun episodes(title: String, year: Int?): Map<Pair<Int, Int>, EpisodeMeta> {
        return try {
            val q = Uri.encode(title)
            val search = MovieBoxApi.mapper.readTree(
                app.get("https://v3-cinemeta.strem.io/catalog/series/top/search=$q.json").text
            )["metas"] ?: return emptyMap()
            val match = search.firstOrNull { m ->
                norm(m["name"]?.asText().orEmpty()) == norm(title) &&
                        (year == null || m["releaseInfo"]?.asText()?.take(4)?.toIntOrNull()?.let { kotlin.math.abs(it - year) <= 1 } != false)
            } ?: return emptyMap()
            val id = match["imdb_id"]?.asText() ?: match["id"]?.asText() ?: return emptyMap()
            val videos = MovieBoxApi.mapper.readTree(
                app.get("https://v3-cinemeta.strem.io/meta/series/$id.json").text
            )["meta"]?.get("videos") ?: return emptyMap()
            videos.mapNotNull { v ->
                val se = v["season"]?.asInt() ?: return@mapNotNull null
                val ep = (v["episode"] ?: v["number"])?.asInt() ?: return@mapNotNull null
                (se to ep) to EpisodeMeta(
                    title = v["name"]?.asText()?.takeIf { it.isNotBlank() },
                    description = (v["overview"] ?: v["description"])?.asText()?.takeIf { it.isNotBlank() },
                    thumbnail = v["thumbnail"]?.asText()?.takeIf { it.isNotBlank() },
                    aired = v["released"]?.asText()?.take(10),
                )
            }.toMap()
        } catch (_: Exception) { emptyMap() }
    }
}

// CDN rejects browser User-Agents (428) and any Referer (429); players must send this UA.
// This exact UA is also what the gateway requires from visitor-login (any other UA -> 440 ServiceNotAvailable).
const val APP_USER_AGENT = "com.community.oneroom/50020134 (Linux; U; Android 13; en_US; 23078RKD5C; Build/TQ2A.230405.003; Cronet/135.0.7012.3)"
