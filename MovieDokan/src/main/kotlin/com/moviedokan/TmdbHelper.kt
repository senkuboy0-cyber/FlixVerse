package com.moviedokan

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import java.net.URLEncoder

/**
 * Backdrop and title logo from TMDB - nothing else comes from TMDB, posters
 * stay from the site and the app title is never altered.
 *
 * Site titles carry upload junk (quality, dub and language markers,
 * season/episode tails), so [searchTitle] strips that for the TMDB query only.
 *
 * Matching rules:
 *   1. name + year first (primary_release_year / first_air_date_year); when
 *      that yields no name match, the search runs again with the name only.
 *   2. name filter (mandatory): a result whose TMDB name is not the cleaned
 *      title is dropped, even when its year matches.
 *   3. among the name matches one result is taken in this order:
 *      exact year -> within +/-1 year -> a single name match regardless of
 *      its year. Otherwise nothing is taken from TMDB.
 *
 * Image language order:
 *   backdrop: no language -> en -> hi -> bn -> any
 *   logo:     en -> no language -> hi -> bn -> any
 */
object TmdbHelper {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().configure(
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false
    )

    /** Upload junk that follows the real title. Bare language words are NOT cut
     * (they can be part of a real name); only their marked forms are:
     * "Hindi ORG", "Bengali Dubbed", "Hindi Not Available", "Dual Audio", ... */
    private val junkTail = Regex(
        """\s*[-–]?\s*\b(Full\s*HD|HDTS|HDRip|BluRay|WEB-?DL|WEBRip|HDTC(\s*V\d+)?|HDCam|DVDScr|""" +
            """Bengali\s+Dubbed(\s+Movie)?|Bangla\s+Dubbed(\s+Movie)?|Hindi\s+Dubbed(\s+Movie)?|Dual\s*Audio|""" +
            """(Bengali|Bangla|Hindi|Tamil|Telugu|English|Korean|Chinese|Japanese)\s+(ORG|Dubbed|Not\s+Available)|""" +
            """ORG(\s+(Hindi|Bangla|Bengali|English))?|E-?Subs?|UnCut|Download|\d{3,4}p|4K|x26[45]|H\.?26[45]|HEVC|AAC|MP3|""" +
            """\d{3,4}\s*MB|\d+(\.\d+)?\s*GB|Hindi\s+Not\s+Available|Season\s*\d+|S\d{1,2}(?!\d)|Ep?\s*\d+|Vol\s*\d+)\b.*$""",
        RegexOption.IGNORE_CASE
    )

    private val bracketPart = Regex("""\([^)]*\)|\[[^\]]*\]""")
    private val zeroWidth = Regex("""[\u200b-\u200f\u2060\ufeff]""")
    private val whitespace = Regex("""\s+""")

    private fun collapse(s: String): String =
        s.replace(zeroWidth, "").replace(whitespace, " ").trim()

    /** Title for the TMDB query only; the app keeps showing the original title. */
    fun searchTitle(title: String): String {
        var s = collapse(title)
        // unbalanced open-paren tail, e.g. "WWE Monday Night Raw (14th December"
        val open = s.indexOf('(')
        if (open >= 0 && s.indexOf(')', open) < 0) s = s.substring(0, open)
        // (...) and [...] parts carry the year, quality and episode-range markers
        s = s.replace(bracketPart, " ")
        var prev: String? = null
        while (prev != s) {
            prev = s
            s = junkTail.replace(collapse(s), " ")
        }
        s = collapse(s).trim(' ', '-', '–', '|', ':')
        return s.ifBlank { collapse(title) }
    }

    /** Name comparison: case, whitespace, dash glyphs and quotes are display variants. */
    private fun norm(s: String?): String {
        var t = collapse((s ?: "").lowercase())
        t = t.replace(Regex("[\u2010\u2012\u2013\u2014\u2015\u2212]"), "-")
        t = t.replace(Regex("[\u2018\u2019\u02BC\u201C\u201D\u2032\u2033]"), "'")
        return t
    }

    private fun JsonNode.nonNullText(key: String): String? =
        this[key]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }

    /** Year of release_date / first_air_date ("2024-05-09" -> 2024). */
    private fun JsonNode.tmdbYear(): Int? =
        (nonNullText("release_date") ?: nonNullText("first_air_date"))
            ?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()

    private fun JsonNode.matchesName(title: String): Boolean {
        val target = norm(title)
        return listOf("title", "name", "original_title", "original_name")
            .any { norm(nonNullText(it)) == target }
    }

    /**
     * Backdrop and logo for one title, or nulls when TMDB has no exact-name
     * match. Nothing else is taken from TMDB.
     */
    suspend fun artwork(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = URLEncoder.encode(title, "UTF-8")

            suspend fun namedResults(extra: String): List<JsonNode> =
                runCatching {
                    mapper.readTree(app.get("$API/search/$kind?api_key=$KEY&query=$query$extra").text)
                }.getOrNull()?.get("results")?.toList().orEmpty()
                    .filter { !it["id"].isNull && it.matchesName(title) }

            // 1. name + year first, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val named = (year?.let { namedResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { namedResults("") }
            if (named.isEmpty()) return TmdbArtwork(null, null)

            // 3. exact year -> +/-1 year -> a single name match -> nothing
            val match = year?.let { y ->
                named.firstOrNull { it.tmdbYear() == y }
                    ?: named.firstOrNull { it.tmdbYear()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: named.singleOrNull() ?: return TmdbArtwork(null, null)

            val images = runCatching {
                mapper.readTree(app.get("$API/$kind/${match["id"].asText()}/images?api_key=$KEY").text)
            }.getOrNull()

            fun image(list: String, order: List<String?>): String? {
                val items = images?.get(list)?.toList().orEmpty().filter { item ->
                    val path = item.nonNullText("file_path")
                    path != null && !path.endsWith(".svg", true)
                }
                // "xx" and blank mark the same thing as null: no language
                fun lang(item: JsonNode): String? =
                    item.nonNullText("iso_639_1")?.takeIf { it != "xx" }
                val picked = order.firstNotNullOfOrNull { wanted ->
                    items.firstOrNull { lang(it) == wanted }
                } ?: items.firstOrNull()
                return picked?.nonNullText("file_path")?.let { "$IMG$it" }
            }

            TmdbArtwork(
                backdrop = image("backdrops", listOf(null, "en", "hi", "bn")),
                logo = image("logos", listOf("en", null, "hi", "bn"))
            )
        } catch (_: Exception) {
            TmdbArtwork(null, null)
        }
    }
}

/** Only backdrop and title logo - nothing else comes from TMDB. */
data class TmdbArtwork(
    val backdrop: String?,
    val logo: String?,
)
