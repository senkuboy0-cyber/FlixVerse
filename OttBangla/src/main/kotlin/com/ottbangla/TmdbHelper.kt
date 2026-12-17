package com.ottbangla

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder

/**
 * Backdrop, title logo and description from TMDB.
 *
 * OttBangla titles are upload names, not clean titles: most carry a
 * "Dual Audio" tail, some "Hindi Dubbed Movie", "Dubbed", "Full Movie" or a
 * season marker like "S05" / "S02" (the site posts each season as its own
 * entry). [searchTitle] drops all of that, plus (...) and [...] parts, for the
 * TMDB search only - the app keeps showing the original title.
 *
 * Search is name + year first, then name only (the API "release" can be
 * -0001 for unpublished dates, which is treated as no year). Series are
 * searched in TMDB tv, movies in TMDB movie. Only a result whose name is
 * exactly the cleaned title (case ignored) is accepted; among those the year
 * must match (exact, then one year either side), else a single exact-name
 * result is used. No exact-name result means nothing is taken from TMDB.
 */
object TmdbHelper {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    /** Upload-name junk that follows the real title. */
    private val junkTail = Regex(
        """\s*\b(Dual\s+Audio|Hindi\s+Dubbed(?:\s+Movie)?|Bangla\s+Dubbed(?:\s+Movie)?|Dubbed|Full\s+Movie)\b.*$""",
        RegexOption.IGNORE_CASE,
    )

    /** Season marker tail: "S05", "Season 5", "- S02". */
    private val seasonTail = Regex(
        """\s*[-–]?\s*(S\d{1,2}|Season\s*\d+)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val whitespace = Regex("""\s+""")

    /** Title for TMDB search only; the app keeps showing the original title. */
    fun searchTitle(title: String): String {
        var s = title
            .replace(Regex("""\([^)]*\)|\[[^\]]*\]"""), " ")  // (...) and [...] parts
            .replace(junkTail, " ")
            .replace(seasonTail, " ")
            .replace(whitespace, " ")
            .trim()
        // "Name:  Sub" with a doubled space came from a removed part; collapse once more
        s = s.replace(":  ", ": ").trim()
        return s.ifEmpty { title }
    }

    private fun norm(s: String?) = s?.trim()?.replace(whitespace, " ")?.lowercase()

    private fun JsonNode.year(): Int? =
        (this["release_date"] ?: this["first_air_date"])?.asText()?.take(4)?.toIntOrNull()

    private fun JsonNode.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf("title", "name", "original_title", "original_name")
            .any { norm(this[it]?.asText()) == t }
    }

    /**
     * Backdrop, logo and description for one title, or nulls when TMDB has no
     * exact-name match. Nothing else is taken from TMDB.
     */
    suspend fun artwork(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String): List<JsonNode> =
                runCatching {
                    mapper.readTree(app.get("$API/search/$kind?api_key=$KEY&query=$query$extra").text)
                }.getOrNull()?.get("results")?.toList().orEmpty()
                    .filter { !it["id"].isNull && it.sameName(title) }

            // Name + year first, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            val images = runCatching {
                mapper.readTree(app.get("$API/$kind/${match["id"].asText()}/images?api_key=$KEY").text)
            }.getOrNull()

            fun image(list: String?, order: List<String?>): String? {
                val items = images?.get(list)?.toList().orEmpty()
                    .filter { item ->
                        val p = item["file_path"]?.asText()
                        !p.isNullOrBlank() && !p.endsWith(".svg", true)
                    }
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it["iso_639_1"].asText("") == (l ?: "") } }
                    ?: items.firstOrNull())
                    ?.get("file_path")?.asText()?.let { "$IMG$it" }
            }
            // Backdrop: no language, en, hi, bn. Logo: en, no language, hi, bn.
            val backdrop = image("backdrops", listOf(null, "en", "hi", "bn"))
            val logo = image("logos", listOf("en", null, "hi", "bn"))
            val description = runCatching {
                mapper.readTree(app.get("$API/$kind/${match["id"].asText()}?api_key=$KEY").text)["overview"]
                    ?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()

            TmdbArtwork(backdrop, logo, description)
        } catch (e: Exception) {
            TmdbArtwork(null, null, null)
        }
    }
}

/** Only backdrop, title logo and description - nothing else comes from TMDB. */
data class TmdbArtwork(
    val backdrop: String?,
    val logo: String?,
    val description: String?,
)
