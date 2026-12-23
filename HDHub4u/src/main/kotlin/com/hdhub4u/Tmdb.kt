package com.hdhub4u

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import java.net.URLEncoder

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
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

/** What TMDB adds to the details page: backdrop and logo. */
data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB for HDHub4u.
 *
 * Resolution order (per spec):
 *  1. A known TMDB id (from the watch-online page __PA_PLAY__.tmdb_id) is used
 *     directly and no search happens.
 *  2. Otherwise an IMDb id is resolved via /find?external_source=imdb_id.
 *  3. Otherwise the title is searched:
 *     - First with the year (primary_release_year / first_air_date_year),
 *       then without the year when nothing came back.
 *     - Only results whose name matches the title exactly (case ignored) are
 *       accepted; a year match alone is never accepted.
 *     - Pick from the exact-name results in this order:
 *       exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 *
 * Title cleaning is only for the TMDB query; the app always shows the full
 * site title. Stripped: "(...)" and "[...]" groups, quality/source markers,
 * everything after the (Year)/(Season N) block and after a pipe.
 *
 * Backdrop language order: no language -> en -> hi -> bn -> any. Logo:
 * en -> no language -> hi -> bn -> any. SVG logos are never used.
 */
object Tmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val QUALITY_MARKERS = listOf(
        "WEB-DL", "WEB DL", "WEBDL", "WEBRip", "WEB-Rip", "WEB Rip", "HDTC", "HDCam", "CAMRip",
        "HDRip", "HD-Rip", "BluRay", "BRRip", "DS4K", "2160p", "1080p", "720p", "576p", "480p",
        "360p", "x264", "x265", "HEVC", "AV1", "10Bit", "Dual Audio", "Multi Audio",
        "Full Movie", "ALL Episodes", "All Episodes", "Complete", "AMZN", "NF Series",
        "PrimeVideo", "JioHotStar", "JioHotstar", "SonyLiV", "ZEE5", "Voot", "V3", "HQ-HDTC",
        "HQ", "HDTS",
    )

    private fun norm(s: String?): String? =
        s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /** Clean a site title for the TMDB query only. The app title stays untouched. */
    fun searchTitle(siteTitle: String): String {
        // "Name (2026) DS4K WEB-DL ..." / "Name (Season 5) WEB-DL ..." -> "Name"
        var t = siteTitle
        Regex("^(.*?)\\s*\\((?:\\d{4}|Season\\s*[^)]*)\\)", RegexOption.IGNORE_CASE)
            .find(t)?.let { t = it.groupValues[1] }
        // drop (...) and [...] groups
        t = t.replace(Regex("\\([^)]*\\)|\\[[^]]*\\]"), " ")
        // cut at every quality / source marker
        for (marker in QUALITY_MARKERS) {
            val i = Regex(Regex.escape(marker), RegexOption.IGNORE_CASE).find(t)
            if (i != null && i.range.first >= 2) {
                t = t.substring(0, i.range.first)
            }
        }
        // cut after a pipe and trim separators
        t = t.substringBefore("|")
        return t.replace(Regex("\\s+"), " ").trim(' ', '.', ':', '-', '–', '—', '|').trim()
            .ifBlank { siteTitle.substringBefore("|").trim() }
    }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    /** The (year, title) pair the site title carries, used for the year filter. */
    fun yearOf(siteTitle: String): Int? =
        Regex("\\((\\d{4})\\)").find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()

    suspend fun resolve(
        tmdbId: Int?,
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        return try {
            val id = tmdbId ?: findByImdb(imdbId, isMovie) ?: searchId(siteTitle, year, isMovie)
            if (id == null) return TmdbArtwork(null, null, null)
            val images = getJson<TmdbImagesResponse>("$API/$kind/$id/images?api_key=$KEY")
            TmdbArtwork(id, pickImage(images.backdrops, nullsFirst = true), pickImage(images.logos, nullsFirst = false))
        } catch (_: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    /** /find/<imdbId>?external_source=imdb_id -> first movie/tv result id. */
    private suspend fun findByImdb(imdbId: String?, isMovie: Boolean): Int? {
        if (imdbId.isNullOrBlank()) return null
        return try {
            val tree = mapper.readTree(
                app.get("$API/find/$imdbId?api_key=$KEY&external_source=imdb_id").text
            )
            val key = if (isMovie) "movie_results" else "tv_results"
            val arr = tree.get(key) ?: return null
            (0 until arr.size()).mapNotNull { arr.get(it)?.get("id")?.asInt() }.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /** Title search with the spec rules (year first, exact name, year ladder). */
    private suspend fun searchId(siteTitle: String, year: Int?, isMovie: Boolean): Int? {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(siteTitle)
        if (title.isBlank()) return null
        val query = URLEncoder.encode(title, "UTF-8")
        suspend fun results(extra: String): List<TmdbSearchItem> = try {
            getJson<TmdbSearchResponse>("$API/search/$kind?api_key=$KEY&query=$query$extra")
                .results.orEmpty().filter { it.id != null && it.sameName(title) }
        } catch (_: Exception) {
            emptyList()
        }
        val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
        // year first, then name only
        val exact = (year?.let { results("&$yearParam=$it") }.orEmpty())
            .ifEmpty { results("") }
        if (exact.isEmpty()) return null

        return year?.let { y ->
            exact.firstOrNull { it.year() == y }?.id
                ?: exact.firstOrNull { (it.year() ?: 0).let { r -> kotlin.math.abs(r - y) <= 1 } }?.id
        } ?: exact.singleOrNull()?.id
    }

    /** language priority: backdrop null->en->hi->bn->any, logo en->null->hi->bn->any; never svg */
    private fun pickImage(list: List<TmdbImageItem>?, nullsFirst: Boolean): String? {
        val items = list.orEmpty()
            .filter { !it.filePath.isNullOrBlank() && !it.filePath.endsWith(".svg", true) }
        if (items.isEmpty()) return null
        val order = if (nullsFirst) listOf(null, "en", "hi", "bn") else listOf("en", null, "hi", "bn")
        val chosen = order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
            ?: items.first()
        return chosen.filePath?.let { "$IMG$it" }
    }
}
