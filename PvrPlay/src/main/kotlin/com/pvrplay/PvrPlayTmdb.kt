package com.pvrplay

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import java.net.URLEncoder

/**
 * TMDB helpers for PvrPlay.
 *
 * - Every PvrPlay URL ends with the TMDB id (…-656908 or the short /movie/656908 form).
 *   When the id is known it is used directly and no search happens.
 * - Only when the id is missing does the fallback search run, with these rules:
 *   1. Search with the year first (primary_release_year / first_air_date_year),
 *      then without the year if nothing came back.
 *   2. Keep only results whose name matches the title exactly (case ignored);
 *      a year match alone is never accepted.
 *   3. Pick from the exact-name results in this order:
 *      exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 * - Title cleaning is only for the TMDB search query; the app always shows the
 *   full site title. Stripped: quality / rip markers, dubbing tags, season-episode
 *   tokens, "(...)" and "[...]" parts and site suffixes.
 * - Backdrop language order: no language -> en -> hi -> bn -> any. Logo: en -> no
 *   language -> hi -> bn -> any. SVG logos are never used.
 */
object PvrPlayTmdb {
    // The public TMDB key the PvrPlay site itself embeds in its player bundle.
    const val KEY = "0cf86c54213b53cde3a962cefaa89d90"
    const val API = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?): String? = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    /** Release year of a search result, from release_date / first_air_date. */
    fun resultYear(node: JsonNode): Int? =
        listOf("release_date", "first_air_date")
            .firstNotNullOfOrNull { node.path(it).asText("").take(4).toIntOrNull() }

    /** Exact-name check against every title field TMDB returns. */
    private fun sameName(node: JsonNode, title: String): Boolean {
        val t = norm(title)
        return listOf("title", "name", "original_title", "original_name")
            .any { norm(node.path(it).asText("")) == t }
    }

    /**
     * Clean a site title for the TMDB query only. The app title stays untouched.
     * Examples derived from real site titles:
     *   "Ramayana: Rise of a Legend (2026) | PvrPlay" -> "Ramayana: Rise of a Legend"
     *   "Avengers: Doomsday [Hindi Dubbed] 1080p WEB-DL" -> "Avengers: Doomsday"
     *   "Recep Ivedik 8: Part 1 (On Tab) *HDCam" -> "Recep Ivedik 8: Part 1"
     *   "Game of Thrones S01E01 Hindi" -> "Game of Thrones"
     */
    fun searchTitle(title: String): String =
        title
            .replace(Regex("\\s*\\*\\S+"), " ")                          // *V3Cam / *HDCam markers
            .replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ")            // (2026), [Hindi], ...
            .replace(Regex("\\b\\d{3,4}p\\b", RegexOption.IGNORE_CASE), " ")   // 720p / 1080p
            .replace(Regex("\\b4k\\b", RegexOption.IGNORE_CASE), " ")
            .replace(
                Regex("\\b(web[- ]?dl|web[- ]?rip|hdrip|hdtc|hdtv|hdts|bluray|blu[- ]?ray|dvdrip|hevc|x264|x265|aac|10bit|dual audio|multi audio|fan dub|hq ?cam|pre[- ?]dvd|org|lin[e]? audio)\\b", RegexOption.IGNORE_CASE),
                " "
            )
            .replace(Regex("\\b(hindi|bengali|bangla|tamil|telugu|kannada|malayalam|english|urdu|marathi|punjabi|korean|japanese|chinese|spanish|arabic|turkish)\\b(dubbed|voice over)?", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\bS\\d{1,2}\\s?E\\d{1,3}\\b", RegexOption.IGNORE_CASE), " ")   // S01E02
            .replace(Regex("\\b(season|series)\\s*\\d{1,2}\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\bepisode\\s*\\d{1,3}\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\|\\s*PvrPlay.*$|—\\s*PvrPlay.*$|- PvrPlay.*$", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s*[-–:]\\s*$"), " ")                       // trailing separator
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { title }

    private suspend fun getJson(url: String): JsonNode? = try {
        mapper.readTree(app.get(url).text)
    } catch (_: Exception) {
        null
    }

    /** Pick the first file whose language matches the wanted order, then any of them. */
    private fun pickImages(node: JsonNode, field: String, order: List<String?>): String? {
        val items = node.path(field)
            .filter { it.path("file_path").asText("").isNotBlank() && !it.path("file_path").asText("").endsWith(".svg", true) }
        val byLang = order.firstNotNullOfOrNull { lang ->
            items.firstOrNull { image ->
                val iso = image.path("iso_639_1").asText("")
                if (lang == null) iso.isBlank() else iso.equals(lang, true)
            }
        }
        return (byLang ?: items.firstOrNull())?.path("file_path")?.asText()?.let { "$IMG$it" }
    }

    /** Backdrop + logo with the language preference rules; both may be null. */
    suspend fun images(kind: String, tmdbId: Int): Pair<String?, String?> {
        val node = getJson("$API/$kind/$tmdbId/images?api_key=$KEY") ?: return null to null
        return Pair(
            pickImages(node, "backdrops", listOf(null, "en", "hi", "bn")),
            pickImages(node, "logos", listOf("en", null, "hi", "bn")),
        )
    }

    /**
     * Resolve the TMDB id for a title without one and return backdrop + logo.
     * Never searches when a real id is supplied.
     */
    suspend fun artwork(
        tmdbId: Int?,
        originalTitle: String,
        year: Int?,
        isMovie: Boolean,
    ): Pair<Int?, Pair<String?, String?>> {
        val kind = if (isMovie) "movie" else "tv"

        // Known TMDB id: use it directly, never search.
        if (tmdbId != null && tmdbId > 0) {
            return tmdbId to images(kind, tmdbId)
        }

        // Fallback search.
        val title = searchTitle(originalTitle)
        return try {
            val query = URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String): List<JsonNode> {
                val node = getJson("$API/search/$kind?api_key=$KEY&query=$query$extra") ?: return emptyList()
                return node.path("results").filter { it.path("id").asInt(0) > 0 && sameName(it, title) }
            }
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = year?.let { exactResults("&$yearParam=$it") }.orEmpty().ifEmpty { exactResults("") }
            if (exact.isEmpty()) return null to (null to null)

            val match = year?.let { y ->
                exact.firstOrNull { resultYear(it) == y }
                    ?: exact.firstOrNull { resultYear(it)?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return null to (null to null)

            val id = match.path("id").asInt(0)
            if (id <= 0) return null to (null to null)
            id to images(kind, id)
        } catch (_: Exception) {
            null to (null to null)
        }
    }

    /** Direct TMDB details, used as a fallback when the site API fails. */
    suspend fun detail(kind: String, tmdbId: Int): ObjectNode? =
        getJson("$API/$kind/$tmdbId?api_key=$KEY&language=en-US") as? ObjectNode

    /** Direct TMDB season episodes, used as a fallback when the site API fails. */
    suspend fun season(kind: String, tmdbId: Int, season: Int): JsonNode? =
        if (kind == "tv") getJson("$API/tv/$tmdbId/season/$season?api_key=$KEY&language=en-US") else null
}
