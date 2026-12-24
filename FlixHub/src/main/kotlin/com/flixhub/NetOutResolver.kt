package com.flixhub

import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject

/**
 * The "NetOut" server on flixhub.us (embed vidout.pages.dev).
 *
 * Its whole catalog is a plain GitHub repository, so no scraping is needed
 * (chain reversed from the vidout player script):
 *
 * 1. Stream urls:
 *      movie: GET {GH}/hls/movie/{tmdbId}            -> plain text, one url
 *      tv:    GET {GH}/hls/tv/{tmdbId}/S{season}.json -> {"1": url, "2": url, ...}
 *    Playlists are "master.txt" HLS manifests (verified playable) that carry
 *    multiple audio tracks (English + Hindi etc.) inside.
 * 2. Every ".../hls3/..." url must have its domain swapped for the rotating
 *    CDN origin in {GH}/evdomain.txt (both Vidout and NetOut read it);
 *    urls without /hls3/ (e.g. /play/... or cf-master.*) are used as-is.
 * 3. Playback: the CDNs answer only to browser requests with the flixhub
 *    referer (verified live: bare requests get a 403 challenge page).
 * 4. Subtitles:
 *      movie: {GH}/sub/movie/{tmdbId}/subtitles.json
 *      tv:    {GH}/sub/tv/{tmdbId}/{season}/{episode}/subtitles.json
 *    both {"subtitles": {"en": url, ...}} plus the Wyzie caption index
 *    (subtitles.vidy.st) by IMDb id, exactly like the site player does.
 */
object NetOutResolver {
    private const val GH = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main"

    // Common two-letter subtitle codes -> display names (rest fall back to the code)
    private val langNames = mapOf(
        "en" to "English", "hi" to "Hindi", "bn" to "Bengali", "ta" to "Tamil", "te" to "Telugu",
        "ml" to "Malayalam", "kn" to "Kannada", "mr" to "Marathi", "pa" to "Punjabi", "ur" to "Urdu",
        "ar" to "Arabic", "de" to "German", "es" to "Spanish", "fr" to "French", "id" to "Indonesian",
        "it" to "Italian", "ja" to "Japanese", "ko" to "Korean", "ms" to "Malay", "nl" to "Dutch",
        "pt" to "Portuguese", "ru" to "Russian", "th" to "Thai", "tr" to "Turkish", "vi" to "Vietnamese",
        "zh" to "Chinese", "fa" to "Persian", "pl" to "Polish", "he" to "Hebrew"
    )

    // The /hls3/ CDN origin rotates; evdomain.txt in the api repo always has
    // the current one. Cached for a few minutes per process.
    @Volatile private var evDomainCache: String? = null
    @Volatile private var evDomainAt: Long = 0

    suspend fun evDomain(): String? {
        evDomainCache?.let { cached ->
            if (System.currentTimeMillis() - evDomainAt < 10 * 60 * 1000) return cached
        }
        return runCatching {
            val t = app.get("$GH/evdomain.txt").text.trim()
            if (t.startsWith("http")) {
                evDomainCache = t.trimEnd('/')
                evDomainAt = System.currentTimeMillis()
                evDomainCache
            } else null
        }.getOrNull()
    }

    /** /hls3/ links get the rotating CDN origin; everything else stays untouched. */
    suspend fun applyEvDomain(url: String): String {
        if (!url.contains("/hls3/")) return url
        val domain = evDomain() ?: return url
        return Regex("^https?://[^/]+").replace(url, domain)
    }

    /**
     * Direct playlist url for one episode (or the whole movie), or null when
     * the title is not on NetOut (older titles often are not).
     */
    suspend fun streamUrl(type: String, tmdbId: Int, season: Int, episode: Int): String? {
        val raw = runCatching {
            if (type == "tv") {
                val body = app.get("$GH/hls/tv/$tmdbId/S${season}.json").text
                JSONObject(body).optString(episode.toString(), "").ifBlank { null }
            } else {
                app.get("$GH/hls/movie/$tmdbId").text.trim().ifBlank { null }
            }
        }.getOrNull() ?: return null
        if (!raw.startsWith("http")) return null
        return applyEvDomain(raw)
    }

    /** Quality label parsed from the playlist url (e.g. .../index-s1080p... -> "1080p"), if present. */
    fun qualityFromUrl(url: String): String? =
        Regex("(\\d{3,4})p").find(url)?.groupValues?.get(1)?.let { "${it}p" }
            ?: Regex("[s/-](\\d{3,4})/").find(url)?.groupValues?.get(1)?.let { "${it}p" }

    class SubEntry(val label: String, val url: String)

    /** Baked-in subtitle files from the api repo (absent for many titles). */
    suspend fun subtitles(type: String, tmdbId: Int, season: Int, episode: Int): List<SubEntry> {
        val url = if (type == "tv") {
            "$GH/sub/tv/$tmdbId/$season/$episode/subtitles.json"
        } else {
            "$GH/sub/movie/$tmdbId/subtitles.json"
        }
        val obj = runCatching { JSONObject(app.get(url).text) }.getOrNull() ?: return emptyList()
        val subs = obj.optJSONObject("subtitles") ?: return emptyList()
        return subs.keys().asSequence().toList().mapNotNull { code ->
            val link = subs.optString(code, "").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            SubEntry(langNames[code] ?: code.uppercase(), link)
        }
    }

    /**
     * Wyzie caption index by IMDb id (the same source the NetOut player uses).
     * Entries carry a release name and sometimes a language; both become labels.
     */
    suspend fun wyzieSubs(imdbId: String?, type: String, season: Int, episode: Int): List<SubEntry> {
        if (imdbId.isNullOrBlank() || !imdbId.startsWith("tt")) return emptyList()
        val url = "https://subtitles.vidy.st/search?id=$imdbId" +
            if (type == "tv") "&season=$season&episode=$episode" else ""
        val arr = runCatching { JSONArray(app.get(url).text) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val link = o.optString("url", "").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val lang = o.optString("lang", "").takeIf { it.isNotBlank() }
            val name = o.optString("name", "").takeIf { it.isNotBlank() }
            SubEntry(langNames[lang] ?: lang ?: name ?: "Subtitle", link)
        }
    }
}
