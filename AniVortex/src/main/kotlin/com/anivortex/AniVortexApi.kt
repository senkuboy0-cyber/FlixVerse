package com.anivortex

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID

// ─────────────────────────────────────────────────────────────
// AniVortex API client.
//
// The API is install-gated: every content call needs a valid
// installation signature (ECDSA P-256).
//
// 1. POST /api/v1/install/challenge  (platform / package / version)
// 2. Generate an EC P-256 key pair + a self-signed X.509 certificate.
//    The certificate is assembled as raw DER by hand (version v3, serial,
//    ecdsa-with-SHA256 alg, CN issuer/subject, validity, the standard
//    SubjectPublicKeyInfo of the public key, signed with SHA256withECDSA)
//    - no certificate library, the app ships none at runtime.
// 3. Sign the proof message
//        ANIVORTEX-INSTALL-REGISTER-V1
//        {challenge_id}
//        {b64url_nopad(sha256(challenge_bytes))}
//    with SHA256withECDSA -> base64url without padding
// 4. POST /api/v1/install/register {challenge_id, certificate_chain:[leaf, leaf],
//    proof_signature} -> {installation_id, key_id}
// 5. Persist the credentials (installation id, key id, PKCS#8 private key);
//    re-register from scratch whenever a signed call answers 401.
//
// Every content call is signed over the canonical string
//        ANIVORTEX-SIGNED-REQUEST-V1
//        {installation_id} {key_id} {timestamp} {request_id}
//        GET {path} {sortedQuery} {bodySha256}
// and sends the signature (base64url, no padding) plus the
// x-anivortex-* headers.
// ─────────────────────────────────────────────────────────────

object AniVortexApi {
    const val API = "https://api.anivortex.in"

    private const val UA = "Dart/3.10 (dart:io)"
    private const val REGISTER_PREFIX = "ANIVORTEX-INSTALL-REGISTER-V1"
    private const val REQUEST_PREFIX = "ANIVORTEX-SIGNED-REQUEST-V1"
    // sha256 of an empty body
    private const val EMPTY_SHA = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private const val CREDS_PATH = "anivortex_install"

    /** the client identity the official app registers with */
    private const val PLATFORM = "android"
    private const val PACKAGE_NAME = "app.anivortex.mobile"
    private const val VERSION_NAME = "5.0.1"
    private const val VERSION_CODE = 503

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    /** installation credentials, persisted across restarts */
    data class Creds(
        val installationId: String,
        val keyId: String,
        val privateKeyB64: String
    )

    @Volatile
    private var cached: Creds? = null

    // ---------------- registration ----------------

    private val jsonHeaders = mapOf(
        "User-Agent" to UA,
        "Content-Type" to "application/json",
        "Accept" to "application/json"
    )

    private fun b64urlNoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun b64urlDecodeOrNull(s: String): ByteArray? = runCatching {
        var t = s.replace('-', '+').replace('_', '/')
        t += "=".repeat((4 - t.length % 4) % 4)
        Base64.decode(t, Base64.DEFAULT)
    }.getOrNull()

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun signEcdsa(privateKey: PrivateKey, message: ByteArray): ByteArray? = runCatching {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(message)
        sig.sign()
    }.getOrNull()

    private fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
    }.generateKeyPair()

    // ───────────── minimal DER writer (X.509 with no crypto library) ─────────────

    /** DER length bytes of a content of `size` bytes */
    private fun derLen(size: Int): ByteArray {
        if (size < 0x80) return byteArrayOf(size.toByte())
        val body = when {
            size <= 0xFF -> byteArrayOf(size.toByte())
            size <= 0xFFFF -> byteArrayOf((size shr 8).toByte(), size.toByte())
            else -> byteArrayOf((size shr 16).toByte(), (size shr 8).toByte(), size.toByte())
        }
        return byteArrayOf((0x80 or body.size).toByte()) + body
    }

    /** one DER element: tag, length, content */
    private fun tlv(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLen(content.size) + content

    /** a dotted OID string as a full DER OBJECT IDENTIFIER element */
    private fun oidElement(oidString: String): ByteArray {
        val parts = oidString.split('.').map { it.toInt() }
        var content = byteArrayOf((parts[0] * 40 + parts[1]).toByte())
        for (p in parts.drop(2)) {
            // base-128, little-endian digits, continuation bit on all but the last
            var v = p
            val digits = mutableListOf<Int>()
            do {
                digits.add(v and 0x7f)
                v = v shr 7
            } while (v > 0)
            for (i in digits.size - 1 downTo 0) {
                val cont = if (i == 0) 0 else 0x80
                content += (digits[i] or cont).toByte()
            }
        }
        return tlv(0x06, content)
    }

    /** AlgorithmIdentifier of ecdsa-with-SHA256 (no parameters) */
    private fun ecdsaSha256AlgId() = tlv(0x30, oidElement("1.2.840.10045.4.3.2"))

    /** a Name with a single CN RDN "anivortex-install" */
    private fun cnName(): ByteArray {
        val atv = tlv(0x30, oidElement("2.5.4.3") + tlv(0x0C, "anivortex-install".toByteArray(Charsets.UTF_8)))
        return tlv(0x30, tlv(0x31, atv))
    }

    /** a UTCTime element of the given epoch millis */
    private fun utcTime(millis: Long): ByteArray {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.timeInMillis = millis
        fun two(n: Int) = "%02d".format(n)
        val s = two(cal.get(java.util.Calendar.YEAR) % 100) +
            two(cal.get(java.util.Calendar.MONTH) + 1) +
            two(cal.get(java.util.Calendar.DAY_OF_MONTH)) +
            two(cal.get(java.util.Calendar.HOUR_OF_DAY)) +
            two(cal.get(java.util.Calendar.MINUTE)) +
            two(cal.get(java.util.Calendar.SECOND)) + "Z"
        return tlv(0x17, s.toByteArray(Charsets.US_ASCII))
    }

    /**
     * Self-signed X.509 v3 certificate for the key pair's public key, DER
     * assembled by hand and signed with SHA256withECDSA. Returned as standard
     * base64 without line wrapping (the certificate_chain form the API takes).
     */
    private fun buildLeafCertificate(keyPair: KeyPair): String? {
        val alg = ecdsaSha256AlgId()
        val name = cnName()
        val now = System.currentTimeMillis()
        val validity = tlv(0x30, utcTime(now - 86_400_000L) + utcTime(now + 10L * 365 * 24 * 3600 * 1000))
        // positive serial: 16 random bytes, sign bit cleared, leading zeros stripped
        val serialBytes = ByteArray(16)
        SecureRandom().nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        var start = 0
        while (start < serialBytes.size - 1 && serialBytes[start] == 0.toByte()) start++
        val serial = tlv(0x02, serialBytes.copyOfRange(start, serialBytes.size))
        val version = tlv(0xA0, tlv(0x02, byteArrayOf(2)))
        // the standard X.509 SubjectPublicKeyInfo DER of the EC public key
        val spki = keyPair.public.encoded ?: return null

        val tbs = tlv(0x30, version + serial + alg + name + validity + name + spki)
        val signature = signEcdsa(keyPair.private, tbs) ?: return null
        val sigBits = tlv(0x03, byteArrayOf(0) + signature)
        val cert = tlv(0x30, tbs + alg + sigBits)
        return Base64.encodeToString(cert, Base64.NO_WRAP)
    }

    /** full challenge -> register flow; the credentials are persisted on success */
    private suspend fun register(): Creds? {
        // 1. challenge
        val challengeRes = app.post(
            "$API/api/v1/install/challenge",
            headers = jsonHeaders,
            json = mapOf(
                "platform" to PLATFORM,
                "package_name" to PACKAGE_NAME,
                "version_name" to VERSION_NAME,
                "version_code" to VERSION_CODE
            )
        )
        val challenge = runCatching { mapper.readValue<ChallengeResponse>(challengeRes.text) }.getOrNull()
        val challengeId = challenge?.challengeId?.takeIf { it.isNotBlank() } ?: return null
        val challengeString = challenge.challenge?.takeIf { it.isNotBlank() } ?: return null

        // 2. key pair + certificate
        val keyPair = generateKeyPair()
        val certB64 = buildLeafCertificate(keyPair) ?: return null

        // 3. proof message: sha256 of the raw challenge bytes, base64url
        val challengeBytes = b64urlDecodeOrNull(challengeString) ?: return null
        val digest = b64urlNoPad(sha256(challengeBytes))
        val message = "$REGISTER_PREFIX\n$challengeId\n$digest".toByteArray(Charsets.UTF_8)
        val proof = signEcdsa(keyPair.private, message)?.let { b64urlNoPad(it) } ?: return null

        // 4. register
        val registerRes = app.post(
            "$API/api/v1/install/register",
            headers = jsonHeaders,
            json = mapOf(
                "challenge_id" to challengeId,
                "certificate_chain" to listOf(certB64, certB64),
                "proof_signature" to proof
            )
        )
        val reg = runCatching { mapper.readValue<RegisterResponse>(registerRes.text) }.getOrNull()
        val installationId = reg?.installationId?.takeIf { it.isNotBlank() } ?: return null
        val keyId = reg?.keyId?.takeIf { it.isNotBlank() } ?: return null

        val creds = Creds(installationId, keyId, Base64.encodeToString(keyPair.private.encoded, Base64.NO_WRAP))
        persist(creds)
        cached = creds
        return creds
    }

    private fun persist(creds: Creds) {
        runCatching { setKey(CREDS_PATH, mapper.writeValueAsString(creds)) }
    }

    private fun restore(): Creds? {
        return runCatching { mapper.readValue<Creds>(getKey<String>(CREDS_PATH) ?: return null) }.getOrNull()
    }

    private fun clear() {
        cached = null
        runCatching { removeKey(CREDS_PATH) }
    }

    private fun privateKeyOf(creds: Creds): PrivateKey? = runCatching {
        KeyFactory.getInstance("EC")
            .generatePrivate(PKCS8EncodedKeySpec(Base64.decode(creds.privateKeyB64, Base64.DEFAULT)))
    }.getOrNull()

    // ---------------- signed requests ----------------

    /**
     * One signed GET. Returns the response text, or null when the request
     * failed / was rejected. A 401 / signature rejection clears the stored
     * credentials and re-registers once before giving up; every other error
     * is a hard failure (no retry).
     */
    private suspend fun signedGet(path: String, params: Map<String, String>): String? {
        var creds = cached ?: restore() ?: register() ?: return null
        for (attempt in 0 until 2) {
            val res = requestOnce(creds, path, params) ?: return null
            when {
                res.isSuccessful -> return res.text
                // auth failure -> re-register and retry once
                res.code == 401 || res.text.contains("invalid_installation_signature") -> {
                    clear()
                    creds = register() ?: return null
                }
                // any other error will not change on a retry
                else -> return null
            }
        }
        return null
    }

    private suspend fun requestOnce(creds: Creds, path: String, params: Map<String, String>): com.lagradost.nicehttp.NiceResponse? {
        val key = privateKeyOf(creds) ?: return null

        // canonical query: params sorted by key, percent-encoded values.
        // URLEncoder alone emits '+' for spaces but the server's canonical
        // string uses %20 - verified live, a '+' query fails with 401.
        val query = params.entries.sortedBy { it.key }.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
        }
        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        val requestId = UUID.randomUUID().toString()
        val canonical = (
            "$REQUEST_PREFIX\n${creds.installationId}\n${creds.keyId}\n$timestamp\n$requestId" +
                "\nGET\n$path\n$query\n$EMPTY_SHA"
            ).toByteArray(Charsets.UTF_8)
        val signature = signEcdsa(key, canonical)?.let { b64urlNoPad(it) } ?: return null

        return runCatching {
            app.get(
                "$API$path" + if (query.isNotEmpty()) "?$query" else "",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "application/json",
                    "x-anivortex-installation-id" to creds.installationId,
                    "x-anivortex-key-id" to creds.keyId,
                    "x-anivortex-request-id" to requestId,
                    "x-anivortex-timestamp" to timestamp,
                    "x-anivortex-signature" to signature
                )
            )
        }.getOrNull()
    }

    private suspend inline fun <reified T> get(path: String, params: Map<String, String> = emptyMap()): T? {
        val text = signedGet(path, params) ?: return null
        return runCatching { mapper.readValue<T>(text) }.getOrNull()
    }

    // ---------------- endpoints ----------------

    /** home sections of a catalog (movie_series / anime / all) */
    suspend fun home(catalog: String): HomeResponse? =
        get("/api/v1/catalog/home", mapOf("catalog" to catalog, "include_adult" to "false"))

    /** available ott platforms */
    suspend fun ottPlatforms(): OttPlatformsResponse? =
        get("/api/v1/catalog/ott-platforms")

    /** one page of an ott platform's titles (cursor pagination) */
    suspend fun ottTitles(slug: String, cursor: String?): OttTitlesResponse? {
        val params = mutableMapOf("limit" to "30", "include_adult" to "false")
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        return get("/api/v1/catalog/ott-platforms/$slug/titles", params)
    }

    /** search */
    suspend fun search(query: String): AniSearchResponse? =
        get("/api/v1/search", mapOf("q" to query, "include_adult" to "false"))

    /** title details */
    suspend fun title(id: Int): TitleDetail? =
        get("/api/v1/titles/$id", mapOf("include_adult" to "false"))

    /** seasons of a series/anime title */
    suspend fun watch(id: Int): WatchResponse? =
        get("/api/v1/titles/$id/watch", mapOf("include_adult" to "false"))

    /** one page of a season's episodes (cursor pagination) */
    suspend fun episodes(seasonId: Int, cursor: String?): EpisodesPage? {
        val params = mutableMapOf("include_adult" to "false")
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        return get("/api/v1/seasons/$seasonId/episodes", params)
    }

    /** playback data (stream sources, download options, subtitles) */
    suspend fun playback(titleId: Int, episodeId: Int?): PlaybackResponse? {
        val params = if (episodeId != null) mapOf("episode_id" to episodeId.toString()) else emptyMap()
        return get("/api/v1/titles/$titleId/playback", params)
    }

    /** every episode of a season (walks the cursor pagination) */
    suspend fun allEpisodes(seasonId: Int): List<Episode> {
        val out = mutableListOf<Episode>()
        var cursor: String? = null
        do {
            val page = episodes(seasonId, cursor) ?: break
            out += page.episodes.orEmpty()
            cursor = if (page.hasMore == true) page.nextCursor else null
        } while (cursor != null)
        return out
    }
}

// ===================== API models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class ChallengeResponse(
    @JsonProperty("challenge_id") val challengeId: String? = null,
    val challenge: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class RegisterResponse(
    @JsonProperty("installation_id") val installationId: String? = null,
    @JsonProperty("key_id") val keyId: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogItem(
    val id: Int? = null,
    val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("release_year") val releaseYear: Int? = null,
    val rating: Double? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("backdrop_url") val backdropUrl: String? = null,
    @JsonProperty("audio_badge") val audioBadge: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HomeSection(
    val key: String? = null,
    val title: String? = null,
    val items: List<CatalogItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HomeResponse(val sections: List<HomeSection>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OttPlatform(
    val slug: String? = null,
    val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OttPlatformsResponse(val platforms: List<OttPlatform>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OttPage(
    @JsonProperty("has_more") val hasMore: Boolean? = null,
    @JsonProperty("next_cursor") val nextCursor: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OttTitlesResponse(
    val items: List<CatalogItem>? = null,
    val page: OttPage? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AniSearchResponse(
    val query: String? = null,
    val items: List<CatalogItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CastMember(
    val name: String? = null,
    val character: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TitleDetail(
    val id: Int? = null,
    val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("release_year") val releaseYear: Int? = null,
    val rating: Double? = null,
    @JsonProperty("votes_label") val votesLabel: String? = null,
    val overview: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("backdrop_url") val backdropUrl: String? = null,
    val country: String? = null,
    val genres: List<String>? = null,
    val languages: List<String>? = null,
    val cast: List<CastMember>? = null,
    @JsonProperty("is_adult") val isAdult: Boolean? = null,
    val recommendations: List<CatalogItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Season(
    val id: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchResponse(
    val seasons: List<Season>? = null,
    val recommendations: List<CatalogItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Episode(
    val id: Int? = null,
    @JsonProperty("season_id") val seasonId: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    val title: String? = null,
    val description: String? = null,
    @JsonProperty("thumbnail_url") val thumbnailUrl: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodesPage(
    @JsonProperty("season_id") val seasonId: Int? = null,
    val episodes: List<Episode>? = null,
    @JsonProperty("has_more") val hasMore: Boolean? = null,
    @JsonProperty("next_cursor") val nextCursor: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaybackSource(
    val id: String? = null,
    val quality: String? = null,
    val format: String? = null,
    val url: String? = null,
    @JsonProperty("fallback_urls") val fallbackUrls: List<String>? = null,
    val headers: Map<String, String>? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null,
    @JsonProperty("file_size_bytes") val fileSizeBytes: Long? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LanguagePlayback(
    @JsonProperty("quality_mode") val qualityMode: String? = null,
    val sources: List<PlaybackSource>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaybackLanguage(
    val code: String? = null,
    val name: String? = null,
    val playback: LanguagePlayback? = null,
    @JsonProperty("download_options") val downloadOptions: List<PlaybackSource>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaybackSubtitle(
    val id: Long? = null,
    @JsonProperty("language_code") val languageCode: String? = null,
    @JsonProperty("language_name") val languageName: String? = null,
    val format: String? = null,
    val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaybackServer(
    val key: String? = null,
    val name: String? = null,
    val languages: List<PlaybackLanguage>? = null,
    val subtitles: List<PlaybackSubtitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlaybackResponse(
    @JsonProperty("title_id") val titleId: Int? = null,
    @JsonProperty("selected_server_key") val selectedServerKey: String? = null,
    val server: PlaybackServer? = null
)
