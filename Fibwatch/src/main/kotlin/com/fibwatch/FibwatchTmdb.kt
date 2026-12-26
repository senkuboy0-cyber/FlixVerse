package com.fibwatch

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import kotlin.math.abs

// ===================== TMDB models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImagesResponse(
    val posters: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
    val logos: List<TmdbImageItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

/** Everything TMDB adds to one Fibwatch item: poster, backdrop and logo. */
data class TmdbArtwork(
    val id: Int? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
)

/**
 * TMDB helper for Fibwatch. Rules (same spirit as the other FlixVerse extensions):
 *
 * - The site title is only cleaned FOR THE SEARCH. The app always shows the full site title.
 *   Site titles look like "Name (Year) S02E07 Bengali ORG BongoBD WEB-DL" - the part before
 *   the "(Year)" is the real name, everything after it is audio/source noise. When a title
 *   has no year the name is cut at the first episode marker or audio/source tag word.
 * - Search 1: name + year (primary_release_year / first_air_date_year).
 *   Search 2 (only when search 1 is empty): name without year.
 * - Exact name match is mandatory: a result whose title / name / original_title /
 *   original_name is not the cleaned name (ignoring case and spacing) is dropped,
 *   even when its year matches.
 * - Final pick among exact-name matches: exact year, then +/-1 year, then the only
 *   exact-name match if there is exactly one, otherwise nothing from TMDB.
 * - Poster language: en -> hi -> bn -> any.
 *   Backdrop language: no language -> en -> hi -> bn -> any.
 *   Logo language: en -> no language -> hi -> bn -> any (never svg).
 * - All TMDB api keys used across this repository rotate round-robin to dodge rate limits.
 */
object FibwatchTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    /** Every TMDB key found in the FlixVerse providers (FourKHDHub / PvrPlay / CineStream / FlixHub ...). */
    private val KEYS = listOf(
        "1865f43a0549ca50d341dd9ab8b29f49",
        "0cf86c54213b53cde3a962cefaa89d90",
        "64b1eeffc3a44a2c809efd22c9f02e13",
        "3b0fa3c43dea59ff255ee83f04849655",
    )
    private val keyIndex = java.util.concurrent.atomic.AtomicInteger(0)
    private fun nextKey(): String = KEYS[Math.floorMod(keyIndex.getAndIncrement(), KEYS.size)]

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    /** Episode / season marker inside a site title: "S02E07", "S21E21", "S01", "E11", "E01-05". */
    private val EPISODE_MARK = Regex(
        """\bS\d{1,2}\s?E\d{1,4}\b|\bE\d{1,3}(?:\s?-\s?\d{1,3})?\b|\bS\d{1,2}\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Audio / language / source tag words that end the useful part of a year-less title. */
    private val TAG_WORD = Regex(
        """\b(?:Bengali|Bangla|Hindi|Dual|Multi|Audio|English|Korean|Dubbed|Sub|Subs|ORG|Original|WEB-?DL|WEBRip|BluRay|HDTC|HDCam|CAM|HDRip|HDTV|Sobsomoy|Chorki|Hoichoi|BongoBD|Bongo|Deepto|Hotstar|JioHotstar|Netflix|Amazon|Prime|Zee5|SonyLiv|SonyLIV|Ullu|Ahoi|Atrangii)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val YEAR_PAREN = Regex("""\((\d{4})\)""")
    private val GROUP_RE = Regex("""\([^)]*\)|\[[^\]]*\]""")

    /** true when the title carries an episode / season marker -> a series item. */
    fun looksLikeSeries(siteTitle: String): Boolean = EPISODE_MARK.containsMatchIn(siteTitle)

    /** "(2026)" of a site title, or null. */
    fun titleYear(siteTitle: String): Int? =
        YEAR_PAREN.find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * The clean name + year used for the TMDB search only.
     * "Dark (2019) S02E07 Dual Audio [Hindi-English] WEB-DL" -> ("Dark", 2019)
     * "Fate Chooses You (2026) E01-05 English Sub"          -> ("Fate Chooses You", 2026)
     */
    fun cleanTitle(siteTitle: String): Pair<String, Int?> {
        val yearMatch = YEAR_PAREN.find(siteTitle)
        val year = yearMatch?.groupValues?.get(1)?.toIntOrNull()
        val base = if (yearMatch != null) {
            siteTitle.substring(0, yearMatch.range.first)
        } else {
            // no year: cut at the first episode marker or audio/source tag word
            val marks = listOfNotNull(
                EPISODE_MARK.find(siteTitle)?.range?.first,
                TAG_WORD.find(siteTitle)?.range?.first,
            ).minOrNull()
            siteTitle.substring(0, marks ?: siteTitle.length)
        }
        val name = base
            .replace(GROUP_RE, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('-', ':')
            .trim()
        // nothing survived the cleaning -> try the full title without any (...) / [...] groups
        if (name.isBlank()) {
            val fallback = siteTitle.replace(GROUP_RE, " ").replace(Regex("""\s+"""), " ").trim()
            return fallback.ifBlank { siteTitle.trim() } to year
        }
        return name to year
    }

    private fun norm(s: String?): String? = s?.trim()?.replace(Regex("""\s+"""), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    /** exact name match (case and spacing ignored) against any of the result's names */
    private fun TmdbSearchItem.sameName(cleanedName: String): Boolean {
        val wanted = norm(cleanedName) ?: return false
        return listOf(title, name, originalTitle, originalName).any { norm(it) == wanted }
    }

    /**
     * TMDB artwork for one site title: poster (main page / search / recommendations too),
     * backdrop and logo for the detail page. Returns empty artwork when nothing matches.
     */
    suspend fun artwork(siteTitle: String, isSeries: Boolean): TmdbArtwork {
        return try {
            val (name, year) = cleanTitle(siteTitle)
            if (name.isBlank()) return TmdbArtwork()

            val kind = if (isSeries) "tv" else "movie"
            val query = URLEncoder.encode(name, "UTF-8")

            suspend fun exactMatches(extra: String): List<TmdbSearchItem> =
                runCatching {
                    mapper.readValue<TmdbSearchResponse>(
                        app.get("$API/search/$kind?api_key=${nextKey()}&query=$query$extra").text
                    )
                }.getOrNull()?.results.orEmpty().filter { it.id != null && it.sameName(name) }

            // step 1: name + year; step 2: name only
            val yearParam = if (kind == "movie") "primary_release_year" else "first_air_date_year"
            var exact = if (year != null) exactMatches("&$yearParam=$year") else emptyList()
            if (exact.isEmpty()) exact = exactMatches("")
            if (exact.isEmpty()) return TmdbArtwork()

            // final pick: exact year -> +/-1 year -> the only exact-name match -> nothing
            val match = if (year != null) {
                exact.firstOrNull { it.year() == year }
                    ?: exact.firstOrNull { r -> r.year()?.let { abs(it - year) <= 1 } == true }
                    ?: exact.singleOrNull()
            } else {
                exact.singleOrNull()
            } ?: return TmdbArtwork()

            val images = runCatching {
                mapper.readValue<TmdbImagesResponse>(
                    app.get("$API/$kind/${match.id}/images?api_key=${nextKey()}").text
                )
            }.getOrNull() ?: return TmdbArtwork(match.id, null, null, null)

            fun pick(list: List<TmdbImageItem>?, order: List<String?>, skipSvg: Boolean = false): String? {
                val items = list.orEmpty()
                    .filter { !it.filePath.isNullOrBlank() }
                    .filter { !skipSvg || !it.filePath!!.endsWith(".svg", ignoreCase = true) }
                if (items.isEmpty()) return null
                val chosen = order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
                return (chosen ?: items.first()).filePath?.let { "$IMG$it" }
            }

            TmdbArtwork(
                match.id,
                poster = pick(images.posters, listOf("en", "hi", "bn", null)),
                backdrop = pick(images.backdrops, listOf(null, "en", "hi", "bn")),
                logo = pick(images.logos, listOf("en", null, "hi", "bn"), skipSvg = true),
            )
        } catch (_: Exception) {
            TmdbArtwork()
        }
    }
}
