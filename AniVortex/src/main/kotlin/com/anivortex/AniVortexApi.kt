package com.anivortex

import android.util.Base64
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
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
// AniVortex API client (all responses are parsed with org.json -
// the same parser the reference client uses, and the app always
// ships it).
//
// The API is install-gated: every content call needs a valid
// installation signature (ECDSA P-256).
//
// 1. POST /api/v1/install/challenge  (platform / package / version)
// 2. Generate an EC P-256 key pair + a self-signed X.509 certificate.
//    The certificate is assembled as raw DER by hand (version v3,
//    serial, ecdsa-with-SHA256 alg, CN issuer/subject, validity,
//    SubjectPublicKeyInfo, signed with SHA256withECDSA) - no
//    certificate library is shipped by the app at runtime.
// 3. Sign the proof message
//        ANIVORTEX-INSTALL-REGISTER-V1
//        {challenge_id}
//        {b64url_nopad(sha256(challenge_bytes))}
// 4. POST /api/v1/install/register {challenge_id,
//    certificate_chain:[leaf, leaf], proof_signature}
//    -> {installation_id, key_id}; persisted across restarts.
//
// Every content call is signed over
//        ANIVORTEX-SIGNED-REQUEST-V1
//        {installation_id} {key_id} {timestamp} {request_id}
//        GET {path} {sortedQuery} {bodySha256}
// and sends the signature (base64url, no padding) plus the
// x-anivortex-* headers. A 401 answer clears the credentials and
// re-registers once.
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
    private const val VERSION_NAME = "5.0.2"
    private const val VERSION_CODE = 505

    // ---------------- credentials ----------------

    data class Creds(
        val installationId: String,
        val keyId: String,
        val privateKeyB64: String
    )

    @Volatile
    private var cached: Creds? = null

    private val jsonHeaders = mapOf(
        "User-Agent" to UA,
        "Content-Type" to "application/json",
        "Accept" to "application/json"
    )

    // ---------------- encoding helpers ----------------

    private fun b64urlNoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun b64urlDecode(s: String): ByteArray? = runCatching {
        var t = s.replace('-', '+').replace('_', '/')
        t += "=".repeat((4 - t.length % 4) % 4)
        Base64.decode(t, Base64.DEFAULT)
    }.getOrNull()

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun sha256Hex(s: String): String =
        sha256(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun signEcdsa(privateKey: PrivateKey, message: ByteArray): ByteArray? = runCatching {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(message)
        sig.sign()
    }.getOrNull()

    // ---------------- DER certificate (no certificate library) ----------------

    private fun derLen(size: Int): ByteArray {
        if (size < 0x80) return byteArrayOf(size.toByte())
        val body = when {
            size <= 0xFF -> byteArrayOf(size.toByte())
            size <= 0xFFFF -> byteArrayOf((size shr 8).toByte(), size.toByte())
            else -> byteArrayOf((size shr 16).toByte(), (size shr 8).toByte(), size.toByte())
        }
        return byteArrayOf((0x80 or body.size).toByte()) + body
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLen(content.size) + content

    private fun oidElement(oidString: String): ByteArray {
        val parts = oidString.split('.').map { it.toInt() }
        var content = byteArrayOf((parts[0] * 40 + parts[1]).toByte())
        for (p in parts.drop(2)) {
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

    /** ecdsa-with-SHA256 AlgorithmIdentifier (no parameters) */
    private fun ecdsaSha256AlgId() = tlv(0x30, oidElement("1.2.840.10045.4.3.2"))

    /** a Name with a single CN RDN */
    private fun cnName(): ByteArray {
        val atv = tlv(0x30, oidElement("2.5.4.3") + tlv(0x0C, "anivortex-install".toByteArray(Charsets.UTF_8)))
        return tlv(0x30, tlv(0x31, atv))
    }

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
     * assembled by hand and signed with SHA256withECDSA; returned as standard
     * base64 without wrapping.
     */
    private fun buildLeafCertificate(keyPair: KeyPair): String? {
        val alg = ecdsaSha256AlgId()
        val name = cnName()
        val now = System.currentTimeMillis()
        val validity = tlv(0x30, utcTime(now - 86_400_000L) + utcTime(now + 365L * 24 * 3600 * 1000))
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

    // ---------------- registration ----------------

    private suspend fun register(): Creds? {
        // 1. challenge
        val challengeRes = runCatching {
            app.post(
                "$API/api/v1/install/challenge",
                headers = jsonHeaders,
                json = mapOf(
                    "platform" to PLATFORM,
                    "package_name" to PACKAGE_NAME,
                    "version_name" to VERSION_NAME,
                    "version_code" to VERSION_CODE
                )
            )
        }.getOrNull() ?: return null
        val challengeObj = runCatching { JSONObject(challengeRes.text) }.getOrNull() ?: return null
        val challengeId = challengeObj.optString("challenge_id").takeIf { it.isNotBlank() } ?: return null
        val challengeString = challengeObj.optString("challenge").takeIf { it.isNotBlank() } ?: return null

        // 2. key pair + certificate
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }.generateKeyPair()
        val certB64 = buildLeafCertificate(keyPair) ?: return null

        // 3. proof message: sha256 of the raw challenge bytes, base64url
        val challengeBytes = b64urlDecode(challengeString) ?: return null
        val digest = b64urlNoPad(sha256(challengeBytes))
        val message = "$REGISTER_PREFIX\n$challengeId\n$digest".toByteArray(Charsets.UTF_8)
        val proof = signEcdsa(keyPair.private, message)?.let { b64urlNoPad(it) } ?: return null

        // 4. register
        val registerRes = runCatching {
            app.post(
                "$API/api/v1/install/register",
                headers = jsonHeaders,
                json = mapOf(
                    "challenge_id" to challengeId,
                    "certificate_chain" to listOf(certB64, certB64),
                    "proof_signature" to proof
                )
            )
        }.getOrNull() ?: return null
        val reg = runCatching { JSONObject(registerRes.text) }.getOrNull() ?: return null
        val installationId = reg.optString("installation_id").takeIf { it.isNotBlank() } ?: return null
        val keyId = reg.optString("key_id").takeIf { it.isNotBlank() } ?: return null

        val creds = Creds(installationId, keyId, Base64.encodeToString(keyPair.private.encoded, Base64.NO_WRAP))
        runCatching { setKey(CREDS_PATH, creds.toJsonString()) }
        cached = creds
        return creds
    }

    /** org.json serialization of the credentials for storage */
    private fun Creds.toJsonString(): String =
        JSONObject()
            .put("installation_id", installationId)
            .put("key_id", keyId)
            .put("private_key", privateKeyB64)
            .toString()

    private fun restore(): Creds? {
        val raw = runCatching { getKey<String>(CREDS_PATH) }.getOrNull() ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val iid = obj.optString("installation_id").takeIf { it.isNotBlank() } ?: return null
            val kid = obj.optString("key_id").takeIf { it.isNotBlank() } ?: return null
            val pk = obj.optString("private_key").takeIf { it.isNotBlank() } ?: return null
            Creds(iid, kid, pk)
        }.getOrNull()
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
     * One signed GET. The response body is returned as a JSONObject (or null
     * on failure). A 401 / signature rejection clears the stored credentials
     * and re-registers once before giving up; every other error is final.
     */
    private suspend fun signedGet(path: String, params: Map<String, String>): JSONObject? {
        var creds = cached ?: restore() ?: register() ?: return null
        for (attempt in 0 until 2) {
            val res = requestOnce(creds, path, params) ?: return null
            when {
                res.isSuccessful -> return runCatching { JSONObject(res.text) }.getOrNull()
                res.code == 401 || res.text.contains("invalid_installation_signature") -> {
                    clear()
                    creds = register() ?: return null
                }
                else -> return null
            }
        }
        return null
    }

    private suspend fun requestOnce(creds: Creds, path: String, params: Map<String, String>): com.lagradost.nicehttp.NiceResponse? {
        val key = privateKeyOf(creds) ?: return null

        // canonical query: params sorted by key, percent-encoded values
        // (URLEncoder's '+' must become '%20' - the server canonical uses
        // percent encoding, verified live: a '+' query answers 401)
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
                    "user-agent" to UA,
                    "accept" to "application/json",
                    "x-anivortex-installation-id" to creds.installationId,
                    "x-anivortex-key-id" to creds.keyId,
                    "x-anivortex-request-id" to requestId,
                    "x-anivortex-timestamp" to timestamp,
                    "x-anivortex-signature" to signature
                )
            )
        }.getOrNull()
    }

    // ---------------- endpoints (JSONObject in, data classes out) ----------------

    /** one catalog card of the home / search / ott lists */
    data class Card(
        val id: Int,
        val title: String,
        val originalTitle: String?,
        val contentType: String?,
        val year: Int?,
        val rating: Double?,
        val posterUrl: String?,
        val backdropUrl: String?
    )

    private fun JSONObject.toCard(): Card? {
        val id = optInt("id", 0)
        if (id <= 0) return null
        val title = optString("title").takeIf { it.isNotBlank() }
            ?: optString("original_title").takeIf { it.isNotBlank() } ?: return null
        return Card(
            id,
            title,
            optString("original_title").takeIf { it.isNotBlank() },
            optString("content_type").takeIf { it.isNotBlank() },
            optInt("release_year").takeIf { it > 0 },
            optDouble("rating").takeIf { !it.isNaN() && it > 0 },
            optString("poster_url").takeIf { it.isNotBlank() },
            optString("backdrop_url").takeIf { it.isNotBlank() }
        )
    }

    private fun JSONArray.cards(): List<Card> =
        (0 until length()).mapNotNull { optJSONObject(it)?.toCard() }

    /** one home section: (key, title, items) */
    data class HomeSection(val key: String, val title: String, val items: List<Card>)

    suspend fun home(catalog: String): List<HomeSection> {
        val root = signedGet(
            "/api/v1/catalog/home",
            mapOf("catalog" to catalog, "include_adult" to "false")
        ) ?: return emptyList()
        val sections = root.optJSONArray("sections") ?: return emptyList()
        return (0 until sections.length()).mapNotNull { i ->
            val s = sections.optJSONObject(i) ?: return@mapNotNull null
            val key = s.optString("key").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            HomeSection(key, s.optString("title").ifBlank { key }, s.optJSONArray("items")?.cards() ?: emptyList())
        }
    }

    /** one page of an ott platform's titles */
    data class OttPage(val items: List<Card>, val hasMore: Boolean, val nextCursor: String?)

    suspend fun ottTitles(slug: String, cursor: String?): OttPage? {
        val params = mutableMapOf("limit" to "30", "include_adult" to "false")
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        val root = signedGet("/api/v1/catalog/ott-platforms/$slug/titles", params) ?: return null
        val page = root.optJSONObject("page")
        return OttPage(
            root.optJSONArray("items")?.cards() ?: emptyList(),
            page?.optBoolean("has_more", false) == true,
            page?.optString("next_cursor")?.takeIf { it.isNotBlank() }
        )
    }

    suspend fun search(query: String): List<Card> {
        val root = signedGet(
            "/api/v1/search",
            mapOf("q" to query, "include_adult" to "false")
        ) ?: return emptyList()
        return root.optJSONArray("items")?.cards() ?: emptyList()
    }

    /** the fields of the details page the provider shows */
    data class Detail(
        val id: Int,
        val title: String,
        val originalTitle: String?,
        val contentType: String?,
        val year: Int?,
        val rating: Double?,
        val votesLabel: String?,
        val overview: String?,
        val posterUrl: String?,
        val backdropUrl: String?,
        val country: String?,
        val genres: List<String>,
        val cast: List<CastMember>,
        val isAdult: Boolean,
        val recommendations: List<Card>
    )

    data class CastMember(val name: String, val character: String?, val profileUrl: String?)

    suspend fun title(id: Int): Detail? {
        val root = signedGet("/api/v1/titles/$id", mapOf("include_adult" to "false")) ?: return null
        val title = root.optString("title").takeIf { it.isNotBlank() }
            ?: root.optString("original_title").takeIf { it.isNotBlank() } ?: return null
        val genres = root.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { g -> g.isNotBlank() } }
        } ?: emptyList()
        val cast = root.optJSONArray("cast")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = c.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                CastMember(name, c.optString("character").takeIf { it.isNotBlank() }, c.optString("profile_url").takeIf { it.isNotBlank() })
            }
        } ?: emptyList()
        return Detail(
            id,
            title,
            root.optString("original_title").takeIf { it.isNotBlank() },
            root.optString("content_type").takeIf { it.isNotBlank() },
            root.optInt("release_year").takeIf { it > 0 },
            root.optDouble("rating").takeIf { !it.isNaN() && it > 0 },
            root.optString("votes_label").takeIf { it.isNotBlank() },
            root.optString("overview").takeIf { it.isNotBlank() },
            root.optString("poster_url").takeIf { it.isNotBlank() },
            root.optString("backdrop_url").takeIf { it.isNotBlank() },
            root.optString("country").takeIf { it.isNotBlank() },
            genres,
            cast,
            root.optBoolean("is_adult", false),
            root.optJSONArray("recommendations")?.cards() ?: emptyList()
        )
    }

    data class Season(val id: Int, val seasonNumber: Int, val episodeCount: Int)

    suspend fun watch(titleId: Int): List<Season> {
        val root = signedGet("/api/v1/titles/$titleId/watch", mapOf("include_adult" to "false")) ?: return emptyList()
        val seasons = root.optJSONArray("seasons") ?: return emptyList()
        return (0 until seasons.length()).mapNotNull { i ->
            val s = seasons.optJSONObject(i) ?: return@mapNotNull null
            val id = s.optInt("id", 0)
            if (id <= 0) return@mapNotNull null
            Season(id, s.optInt("season_number", 1), s.optInt("episode_count"))
        }
    }

    data class Episode(
        val id: Int,
        val seasonNumber: Int,
        val episodeNumber: Int,
        val title: String?,
        val description: String?,
        val thumbnailUrl: String?,
        /** the episode has playable servers - false marks an announced-but-unreleased slot */
        val hasServers: Boolean = false
    )

    /** every episode of a season (walks the cursor pagination) */
    suspend fun allEpisodes(seasonId: Int): List<Episode> {
        val out = mutableListOf<Episode>()
        var cursor: String? = null
        do {
            val params = mutableMapOf("include_adult" to "false")
            if (!cursor.isNullOrBlank()) params["cursor"] = cursor
            val root = signedGet("/api/v1/seasons/$seasonId/episodes", params) ?: break
            val eps = root.optJSONArray("episodes") ?: break
            for (i in 0 until eps.length()) {
                val e = eps.optJSONObject(i) ?: continue
                val id = e.optInt("id", 0)
                if (id <= 0) continue
                out.add(
                    Episode(
                        id,
                        e.optInt("season_number", 1),
                        e.optInt("episode_number"),
                        e.optString("title").takeIf { it.isNotBlank() },
                        e.optString("description").takeIf { it.isNotBlank() },
                        e.optString("thumbnail_url").takeIf { it.isNotBlank() },
                        (e.optJSONArray("available_servers")?.length() ?: 0) > 0
                    )
                )
            }
            cursor = if (root.optBoolean("has_more", false)) {
                root.optString("next_cursor").takeIf { it.isNotBlank() }
            } else null
        } while (cursor != null)
        return out
    }

    // ---------------- playback ----------------

    data class PlaybackSource(
        val id: String?,
        val quality: String?,
        val format: String?,
        val url: String,
        val fallbackUrls: List<String>,
        val headers: Map<String, String>,
        val fileSizeBytes: Long?
    )

    data class PlaybackLanguage(
        val code: String?,
        val name: String?,
        val sources: List<PlaybackSource>,
        val downloadOptions: List<PlaybackSource>
    )

    data class PlaybackSubtitle(
        val languageCode: String?,
        val languageName: String?,
        val format: String?,
        val url: String
    )

    data class Playback(
        val serverName: String?,
        val languages: List<PlaybackLanguage>,
        val subtitles: List<PlaybackSubtitle>
    )

    private fun JSONObject.toSource(): PlaybackSource? {
        val url = optString("url").takeIf { it.startsWith("http") } ?: return null
        fun headersOf(): Map<String, String> {
            val h = optJSONObject("headers") ?: return emptyMap()
            val out = mutableMapOf<String, String>()
            for (key in h.keys()) {
                val v = h.optString(key)
                if (v.isNotBlank()) out[key] = v
            }
            return out
        }
        val fallbacks = optJSONArray("fallback_urls")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { it.startsWith("http") } }
        } ?: emptyList()
        return PlaybackSource(
            optString("id").takeIf { it.isNotBlank() },
            optString("quality").takeIf { it.isNotBlank() },
            optString("format").takeIf { it.isNotBlank() },
            url,
            fallbacks,
            headersOf(),
            optLong("file_size_bytes").takeIf { it > 0 }
        )
    }

    /**
     * Fresh playback data. Both stream field name generations are read
     * (qualities / sources) and both subtitle field shapes (label /
     * language_name) so a server rename cannot empty the link list.
     */
    suspend fun playback(titleId: Int, episodeId: Int?): Playback? {
        val params = mutableMapOf("include_adult" to "false")
        if (episodeId != null) params["episode_id"] = episodeId.toString()
        val root = signedGet("/api/v1/titles/$titleId/playback", params) ?: return null
        val server = root.optJSONObject("server") ?: return null
        val languages = mutableListOf<PlaybackLanguage>()
        val langs = server.optJSONArray("languages")
        if (langs != null) {
            for (i in 0 until langs.length()) {
                val l = langs.optJSONObject(i) ?: continue
                val playback = l.optJSONObject("playback")
                // current shape: sources; older shape: qualities
                val sourcesJson = playback?.optJSONArray("sources")
                    ?: playback?.optJSONArray("qualities")
                val sources = (0 until (sourcesJson?.length() ?: 0))
                    .mapNotNull { sourcesJson?.optJSONObject(it)?.toSource() }
                val downloads = l.optJSONArray("download_options")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.toSource() }
                } ?: emptyList()
                languages.add(
                    PlaybackLanguage(
                        l.optString("code").takeIf { it.isNotBlank() },
                        l.optString("name").takeIf { it.isNotBlank() },
                        sources,
                        downloads
                    )
                )
            }
        }
        val subtitles = mutableListOf<PlaybackSubtitle>()
        val subs = server.optJSONArray("subtitles")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val url = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                subtitles.add(
                    PlaybackSubtitle(
                        s.optString("language_code").takeIf { it.isNotBlank() },
                        s.optString("language_name").takeIf { it.isNotBlank() }
                            ?: s.optString("label").takeIf { it.isNotBlank() }
                            ?: s.optString("language").takeIf { it.isNotBlank() },
                        s.optString("format").takeIf { it.isNotBlank() },
                        url
                    )
                )
            }
        }
        return Playback(
            server.optString("name").takeIf { it.isNotBlank() },
            languages,
            subtitles
        )
    }
}
