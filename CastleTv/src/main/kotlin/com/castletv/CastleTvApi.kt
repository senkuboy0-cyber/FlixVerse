package com.castletv

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64DecodeArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The one place that knows where the Castle API lives; the provider reads its mainUrl from here. */
object CastleTvApi {
    const val MAIN_URL = "https://api.hlowb.com"
}

// ===================== Castle API responses =====================
data class CastleApiResponse(
    val code: Int,
    val msg: String,
    val data: String? = null
)

data class SecurityKeyResponse(
    val code: Int,
    val msg: String,
    val data: String
)

// Wrapper for the decrypted response
data class DecryptedResponse(
    val code: Int,
    val msg: String,
    val data: HomePageData
)

data class HomePageData(
    val page: Int? = null,
    val pages: Int? = null,
    val size: Int? = null,
    val total: Int? = null,
    val rows: List<HomePageRow>? = null
)

data class HomePageRow(
    val id: Long? = null,
    val name: String? = null,
    val coverImage: String? = null,
    val coverImageHeight: Int? = null,
    val coverImageWidth: Int? = null,
    val type: Int? = null,
    val redirectType: Int? = null,
    val briefIntroduction: String? = null,
    val contents: List<ContentItem>? = null
)

data class ContentItem(
    val title: String? = null,
    val coverImage: String? = null,
    val redirectType: Int? = null,
    val redirectId: Long? = null,
    val movieType: Int? = null,
    val score: Double? = null,
    val publishTime: Long? = null,
    val heat: Int? = null,
    val order: Int? = null,
    val unlockPlayback: Boolean? = null,
    val languages: List<String>? = null,
    val excludeChannelIds: List<String>? = null,
    val memberLevel: Int? = null,
    val standardExpireTime: Long? = null,
    val indiaResolutionLabel: String? = null,
    val standardNewExpireTime: Long? = null,
    val countdownHourNew: Int? = null,
    val countdownHour: Int? = null,
    val serverTime: Long? = null,
    val woolUser: Any? = null
)

// Data classes for movie/series details
data class MovieDetailsResponse(
    val code: Int,
    val msg: String,
    val data: MovieDetails
)

data class MovieDetails(
    val id: Long? = null,
    val title: String? = null,
    val score: Double? = null,
    val movieType: Int? = null,
    val movieTypeName: String? = null,
    val coverHorizontalImage: String? = null,
    val coverVerticalImage: String? = null,
    val unlockPlayback: Boolean? = null,
    val seasonDescription: String? = null,
    val languages: List<String>? = null,
    val lastEpisodeCount: Int? = null,
    val serverTime: Long? = null,
    val totalNumber: Int? = null,
    val woolUser: Boolean? = null,
    val briefIntroduction: String? = null,
    val publishTime: Long? = null,
    val tags: List<String>? = null,
    val countries: List<String>? = null,
    val isAuthorized: Boolean? = null,
    val originalTitle: String? = null,
    val directors: List<Person>? = null,
    val actors: List<Person>? = null,
    val episodes: List<ApiEpisode>? = null,
    val seasonNumber: Int? = null,
    val updateNumber: Int? = null,
    val watchCount: Long? = null,
    val commentTotal: Int? = null,
    val previewTime: Int? = null,
    val seasons: List<Season>? = null,
    val audioTags: List<String>? = null,
    val countryIds: List<Long>? = null,
    val tagIds: List<Long>? = null,
    val resolution: Int? = null,
    val indiaResolutionLabel: String? = null,
    val titbits: List<Titbit>? = null,
    val honorTag: Any? = null,
    val downloadTag: Any? = null
)

data class Person(
    val id: Long? = null,
    val name: String? = null,
    val avatar: String? = null
)

data class ApiEpisode(
    val id: Long? = null,
    val title: String? = null,
    val number: Int? = null,
    val coverImage: String? = null,
    val duration: Int? = null,
    val videos: List<VideoQuality>? = null,
    val playResolution: Int? = null,
    val mobileTrafficPlayResolution: Int? = null,
    val tracks: List<Track>? = null,
    val onlineTime: Long? = null
)

data class VideoQuality(
    val resolution: Int? = null,
    val resolutionDescription: String? = null,
    val size: Long? = null,
    val premiumProPermission: Boolean? = null
)

data class Track(
    val languageId: Int? = null,
    val languageName: String? = null,
    val abbreviate: String? = null,
    val isDefault: Boolean? = null,
    val existIndividualVideo: Boolean? = null,
    val subtitles: List<Any>? = null,
    val order: Int? = null,
    val index: Int? = null
)

data class Season(
    val movieId: Long? = null,
    val number: Int? = null,
    val description: String? = null,
    val isCurrent: Boolean? = null
)

data class Titbit(
    val id: String? = null,
    val name: String? = null,
    val videoCategory: Int? = null,
    val coverImage: String? = null
)

// Data classes for search response
data class SearchApiResponse(
    val code: Int,
    val msg: String,
    val data: SearchData
)

// getRecommend: data is a plain list of titles
data class RecommendResponse(
    val code: Int,
    val msg: String,
    val data: List<SearchResultItem>? = null
)

data class SearchData(
    val page: Int? = null,
    val pages: Int? = null,
    val size: Int? = null,
    val total: Int? = null,
    val rows: List<SearchResultItem>? = null
)

data class SearchResultItem(
    val id: Long? = null,
    val title: String? = null,
    val score: Double? = null,
    val movieType: Int? = null,
    val movieTypeName: String? = null,
    val coverHorizontalImage: String? = null,
    val coverVerticalImage: String? = null,
    val unlockPlayback: Boolean? = null,
    val seasonDescription: String? = null,
    val languages: List<String>? = null,
    val lastEpisodeCount: Int? = null,
    val serverTime: Long? = null,
    val woolUser: Boolean? = null,
    val briefIntroduction: String? = null,
    val publishTime: Long? = null,
    val tags: List<String>? = null,
    val countries: List<String>? = null
)

// Data classes for video/streaming response
data class VideoResponse(
    val code: Int,
    val msg: String,
    val data: VideoData
)

data class VideoData(
    val videoUrl: String? = null,
    val expireTime: Long? = null,
    val isPreview: Boolean? = null,
    val videos: List<VideoQuality>? = null,
    val subtitles: List<SubtitleData>? = null,
    val inBlacklist: Boolean? = null,
    val permissionDenied: Boolean? = null
)

data class SubtitleData(
    val languageId: Int? = null,
    val abbreviate: String? = null,
    val title: String? = null,
    val url: String? = null,
    val isDefault: Boolean? = null,
    val isAI: Int? = null
)

// ===================== Crypto =====================

/**
 * Castle responses are AES/CBC/PKCS5 encrypted.
 * Key = base64-decoded security key + build suffix, padded or cut to 16 bytes. IV = key.
 */
object CastleCrypto {
    private fun deriveKey(apiKeyB64: String, suffix: String): ByteArray {
        val keyMaterial = base64DecodeArray(apiKeyB64) + suffix.toByteArray(StandardCharsets.US_ASCII)
        return when {
            keyMaterial.size < 16 -> keyMaterial + ByteArray(16 - keyMaterial.size)
            keyMaterial.size > 16 -> keyMaterial.copyOfRange(0, 16)
            else -> keyMaterial
        }
    }

    fun decrypt(encryptedB64: String, apiKeyB64: String, suffix: String): String? {
        return try {
            val aesKey = deriveKey(apiKeyB64, suffix)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesKey))
            String(cipher.doFinal(base64DecodeArray(encryptedB64)), StandardCharsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}

// ===================== Device registration =====================

/**
 * Castle only serves playback to a registered device: a device report is POSTed to
 * share-init/v1.8.7/init/ainit and the server replies with a guid. That guid, sent
 * in the headers of every film-api call, is what turns inBlacklist=false into a real
 * video url. The guid and the deviceId are generated once and kept in the plugin's
 * own SharedPreferences.
 *
 * The report is AES/CBC/PKCS5 encrypted with a fixed key that serves as key AND IV,
 * then base64 without line breaks, wrapped as {"val": "..."}.
 */
object CastleRegister {
    private const val PREFS = "CastleTvDevice"
    private const val PARAM_KEY = "hecQmcWkufMbEsBf" // fixed AES key of the report payload

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    /** Persistent per-install identity: the deviceId header. */
    private var deviceId: String? = null

    fun init(context: android.content.Context) {
        if (prefs == null) {
            prefs = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        }
    }

    private fun stored(): String? = prefs?.getString("deviceId", null)

    fun getDeviceId(): String {
        deviceId?.let { return it }
        val saved = stored()
        if (!saved.isNullOrBlank()) return saved.also { deviceId = it }
        val fresh = java.util.UUID.randomUUID().toString()
        prefs?.edit()?.putString("deviceId", fresh)?.apply()
        deviceId = fresh
        return fresh
    }

    /** The server-assigned guid, registering the device on first use. Needs the security key. */
    suspend fun guid(mainUrl: String, securityKey: String, decrypt: (String, String) -> String?): String? {
        val saved = prefs?.getString("guid", null)
        if (!saved.isNullOrBlank()) return saved
        val assigned = register(mainUrl, securityKey, decrypt) ?: return null
        prefs?.edit()?.putString("guid", assigned)?.apply()
        return assigned
    }

    /** Headers every film-api POST must carry; playback calls are rejected without them. */
    fun headers(guid: String): Map<String, String> = mapOf(
        "version" to "2.1.5",
        "versionCode" to "166",
        "clientType" to "1",
        "deviceId" to getDeviceId(),
        "guid" to guid,
        "channel" to "IndiaA",
        "timestamp" to System.currentTimeMillis().toString(),
        "nonce" to java.util.UUID.randomUUID().toString().replace("-", ""),
    )

    /**
     * The device report the server expects in the ainit registration call.
     * Identity fields come from this device where possible.
     */
    private fun report(guid: String): Map<String, Any> = linkedMapOf(
        "apkChannel" to "IndiaA",
        "apkPackageName" to "com.external.castle",
        "apkSignSha1sn" to CastleVideoRequest.APK_SIGN_KEY,
        "apkVersionCode" to "166",
        "apkVersionName" to "2.1.5",
        "cid" to "",
        "customDeviceId" to getDeviceId(),
        "deviceBrand" to (android.os.Build.BRAND ?: "google"),
        "deviceName" to (android.os.Build.MODEL ?: "Pixel 7"),
        "deviceType" to "1",
        "guid" to guid,
        "localeIso3Country" to "IND",
        "localeIso3Language" to "eng",
        "mockLocation" to false,
        "networkCountryIso" to "in",
        "networkMcc" to "405",
        "networkOperatorCode" to "405870",
        "networkOperatorName" to "Airtel",
        "osName" to "Android",
        "osVersion" to (android.os.Build.VERSION.RELEASE ?: "13"),
        "proxy" to false,
        "root" to false,
        "simCountryIso" to "in",
        "simOperatorName" to "Airtel",
        "simulator" to false,
        "timeZoneId" to (java.util.TimeZone.getDefault().id.ifBlank { "Asia/Kolkata" }),
        "usbDebug" to false,
        "vpn" to false,
    )

    private fun encryptVal(json: String): String? = try {
        val key = PARAM_KEY.toByteArray(Charsets.UTF_8)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.IvParameterSpec(key))
        android.util.Base64.encodeToString(cipher.doFinal(json.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }

    private suspend fun register(mainUrl: String, securityKey: String, decrypt: (String, String) -> String?): String? {
        return try {
            // Send the report with a fresh random guid; the server replies with the assigned one.
            val transientGuid = java.util.UUID.randomUUID().toString()
            val json = ObjectMapper().writeValueAsString(report(transientGuid))
            val wrapped = mapOf("val" to (encryptVal(json) ?: return null))
            val url = "$mainUrl/share-init/v1.8.7/init/ainit?clientType=1&packageName=com.external.castle&channel=IndiaA&lang=en-US"
            val raw = app.post(
                url = url,
                headers = headers(transientGuid),
                requestBody = ObjectMapper().writeValueAsString(wrapped)
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
            ).text
            val encrypted = try {
                ObjectMapper().readTree(raw).path("data").asText(raw)
            } catch (e: Exception) {
                raw
            }
            val decrypted = decrypt(encrypted, securityKey) ?: return null
            val node = ObjectMapper().readTree(decrypted)
            val assigned = node.path("data").path("guid").asText(null)
            if (!assigned.isNullOrBlank()) assigned else null
        } catch (e: Exception) {
            null
        }
    }
}

// ===================== HLS URL helpers =====================

data class HlsParts(
    val domain: String,    // hsxcon.com etc.
    val path: String,      // hls_mps, or hls for older titles
    val hash: String,
    val indexFile: String, // index_266.m3u8 (preview suffix removed)
)

object CastleHls {
    // Previews are named index_preview2_N.m3u8 (index_preview_N.m3u8 on older titles);
    // the full playlist is always index_N.m3u8, one number per audio language.
    private val hlsRegex = Regex(
        """https://img\d*\.([^/]+)/(hls_mps|hls)/([a-f0-9]+)/[^/]+/index(?:_preview2?)?_(\d+)\.m3u8"""
    )

    /** Parse domain, path, hash and full index file from any Castle HLS URL (preview or full). */
    fun parse(videoUrl: String): HlsParts? {
        val m = hlsRegex.find(videoUrl) ?: return null
        return HlsParts(
            domain = m.groupValues[1],
            path = m.groupValues[2],
            hash = m.groupValues[3],
            indexFile = "index_${m.groupValues[4]}.m3u8",
        )
    }

    /**
     * Full (non-preview) playlist for a quality folder, on the unsigned img.{domain} host
     * (img1 returns 403 without a signature).
     * Each quality of the same title can sit under either hls_mps or hls, so both are returned,
     * the path the API gave first.
     */
    fun qualityUrls(p: HlsParts, quality: Int): List<String> =
        listOf(p.path, if (p.path == "hls") "hls_mps" else "hls").map { path ->
            "https://img.${p.domain}/$path/${p.hash}/$quality/${p.indexFile}"
        }
}

// ===================== getVideo2 request body =====================

object CastleVideoRequest {
    const val APK_SIGN_KEY = "ED0955EB04E67A1D9F3305B95454FED485261475"

    fun body(movieId: String, episodeId: String, resolution: Int, languageId: Int?): Map<String, String> {
        val body = linkedMapOf(
            "mode" to "1",
            "appMarket" to "GuanWang",
            "clientType" to "1",
            "woolUser" to "false",
            "apkSignKey" to APK_SIGN_KEY,
            "androidVersion" to "13",
            "movieId" to movieId,
            "episodeId" to episodeId,
            "isNewUser" to "true",
            "resolution" to resolution.toString(),
            "packageName" to "com.external.castle",
            "channel" to "IndiaA",
        )
        if (languageId != null) body["languageId"] = languageId.toString()
        return body
    }
}
