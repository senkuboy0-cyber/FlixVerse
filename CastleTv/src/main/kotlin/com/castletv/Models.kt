package com.castletv

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64DecodeArray
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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

// ===================== TMDB =====================

data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

data class TmdbImagesResponse(
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

data class TmdbShowResponse(
    val seasons: List<TmdbSeasonBase>? = null
)

data class TmdbSeasonBase(
    @JsonProperty("season_number") val seasonNumber: Int? = null
)

data class TmdbSeasonResponse(
    val episodes: List<TmdbEpisode>? = null
)

data class TmdbEpisode(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null
)

data class TmdbArtwork(
    val backdrop: String?,
    val logo: String?,
    val tmdbId: Int?
)

/**
 * Backdrop and title logo from TMDB.
 * Castle titles are already clean, so the title is searched as it is (name + year first, then name only):
 * series in TMDB tv, movies in TMDB movie.
 * Only a result whose name is exactly the Castle title (case ignored) is accepted.
 * Among those, the release year must match (exact, then one year either side);
 * if no year fits but there is just one exact-name result, that one is used.
 * No exact-name result means nothing is taken from TMDB.
 */
object CastleTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?) = s?.trim()?.replace(Regex("""\s+"""), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /** Title for TMDB search only: (...) and [...] parts removed. The app keeps showing the original title. */
    private fun searchTitle(title: String): String =
        title.replace(Regex("""\([^)]*\)|\[[^\]]*\]"""), " ").replace(Regex("""\s+"""), " ").trim()
            .ifEmpty { title }

    suspend fun artwork(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = java.net.URLEncoder.encode(title, "UTF-8")
            // Exact-name results of one search; name is always matched, with or without the year
            suspend fun exactResults(extra: String) = mapper.readValue<TmdbSearchResponse>(
                app.get("$API/search/$kind?api_key=$KEY&query=$query$extra").text
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }
            // Name + year first, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            val images = mapper.readValue<TmdbImagesResponse>(
                app.get("$API/$kind/${match.id}/images?api_key=$KEY").text
            )
            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
            // All languages fetched; the first image of the first listed language wins, else the first image (never svg)
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } } ?: items.firstOrNull())
                    ?.filePath?.let { "$IMG$it" }
            }
            // Backdrop: no language, en, hi, bn. Logo: en, no language, hi, bn.
            val backdrop = pick(images.backdrops, listOf(null, "en", "hi", "bn"))
            val logo = pick(images.logos, listOf("en", null, "hi", "bn"))
            
            TmdbArtwork(backdrop, logo, match.id)
        } catch (e: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    /** Fetches all TMDB episodes for a TV show, ignores Season 0 (Specials), and flattens them into a sorted list. */
    suspend fun getAllEpisodes(tmdbId: Int): List<TmdbEpisode> {
        return try {
            val showRes = app.get("$API/tv/$tmdbId?api_key=$KEY").text
            val show = mapper.readValue<TmdbShowResponse>(showRes)
            
            val validSeasons = show.seasons.orEmpty().mapNotNull { it.seasonNumber }.filter { it > 0 }
            
            val allEps = mutableListOf<TmdbEpisode>()
            coroutineScope {
                validSeasons.map { sNum ->
                    async {
                        try {
                            val sRes = app.get("$API/tv/$tmdbId/season/$sNum?api_key=$KEY").text
                            mapper.readValue<TmdbSeasonResponse>(sRes).episodes.orEmpty()
                        } catch (e: Exception) {
                            emptyList()
                        }
                    }
                }.awaitAll().forEach { allEps.addAll(it) }
            }
            
            allEps.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        } catch (e: Exception) {
            emptyList()
        }
    }
}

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
 * Castle 2.1.4+ (Dec 2026) registers the device at startup: an AES-wrapped device
 * report goes to share-init/v1.8.7/init/ainit and the server answers with a guid.
 * film-api/v2.0.7/movie/getVideo2 requires that guid in its headers; without a
 * registered guid the server replies inBlacklist=true and never returns a URL
 * (this is what broke playback in this extension).
 *
 * The report is AES/CBC/PKCS5 encrypted with the constant returned by
 * DqNativeSignUtil.signParamKeyFromJNI() inside libbasedqso.so, used as key AND IV,
 * then base64 (newlines removed).
 */
object CastleRegister {
    private const val PREFS = "CastleTvDevice"
    private const val PARAM_KEY = "hecQmcWkufMbEsBf" // libbasedqso.so signParamKeyFromJNI()

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    /** Persistent per-install identity: the deviceId header and the install-time values. */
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

    /** Headers the app's RequestSignInterceptor adds to every film-api POST. */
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
     * RegionCheckPhoneDataFeatureBody (vl.d2 in the app), AES-wrapped as "val".
     * Device identity comes from the real device where possible; the rest is the
     * same shape the app sends.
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
    // 2.1.5 serves previews as index_preview2_392.m3u8; older titles used index_preview_392.m3u8.
    // The full playlist is always index_392.m3u8, one number per audio language.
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
