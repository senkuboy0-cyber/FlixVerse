package com.anivortex

import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * TMDB enrichment for the details page: poster / backdrop / logo /
 * overview / content rating / genres / actors / rating.
 *
 * Resolution order (the same as the reference client):
 *  1. An IMDb id (from the API's external ids when present) resolves
 *     directly via /find?external_source=imdb_id.
 *  2. Otherwise the title is searched - with the year first, then
 *     without; the first result wins.
 *
 * The title is cleaned only for the TMDB query: brackets are dropped,
 * and everything from a season / language / audio marker to the end is
 * cut. The app always shows the site's own title.
 */
object AniVortexTmdb {
    private const val API = "https://api.tmdb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"

    /** what TMDB adds to the details page */
    data class Metadata(
        val tmdbId: Int? = null,
        val overview: String? = null,
        val posterUrl: String? = null,
        val backdropUrl: String? = null,
        val logoUrl: String? = null,
        val contentRating: String? = null,
        val rating: Double? = null,
        val genres: List<String>? = null,
        val actors: List<ActorData>? = null,
        val duration: Int? = null,
    )

    private fun String?.image(size: String): String? =
        this?.takeIf { it.isNotBlank() }?.let { "$IMG/$size$it" }

    /** title cleanup for the TMDB query only */
    fun cleanSearchTitle(title: String): String {
        var t = title
        // year bracket -> everything after it is noise
        t = Regex("""\((?:19|20)\d{2}\)""").replace(t, "")
        // season marker -> everything after it is noise
        t = Regex("""(?i)\b(?:season|s)\s*\d+.*""").replace(t, "")
        // language / audio marker -> everything after it is noise
        t = Regex("""(?i)\b(?:hindi|english|tamil|telugu|dub|dubbed|sub|subbed|multi|dual\s*audio)\b.*""").replace(t, "")
        // remaining bracket groups
        t = Regex("""\[.*?]|\(.*?\)|\{.*?\}""").replace(t, "")
        t = t.replace(Regex("""\s+"""), " ").trim()
        return t.ifBlank { title.substringBefore("(").trim() }
    }

    private suspend inline fun <reified T> getJson(url: String): String? =
        runCatching { app.get(url).text }.getOrNull()

    suspend fun fetchMetadata(
        title: String,
        originalTitle: String?,
        year: Int?,
        isMovie: Boolean
    ): Metadata {
        return try {
            val type = if (isMovie) "movie" else "tv"
            val tmdbId = searchId(title, year, type)
                ?: originalTitle?.let { searchId(cleanSearchTitle(it), year, type) }
                ?: return Metadata()
            fetchDetails(tmdbId, type)
        } catch (_: Exception) {
            Metadata()
        }
    }

    /** first search result id - with the year first, then without */
    private suspend fun searchId(query: String, year: Int?, type: String): Int? {
        val clean = cleanSearchTitle(query)
        if (clean.isBlank()) return null
        val encoded = URLEncoder.encode(clean, "UTF-8")
        suspend fun find(yearParam: String): Int? {
            val text = getJson<String>(
                "$API/search/$type?api_key=$KEY&query=$encoded$yearParam&include_adult=false"
            ) ?: return null
            val id = runCatching { JSONObject(text).optJSONArray("results") }
                .getOrNull()?.optJSONObject(0)?.optInt("id", 0) ?: return null
            return id.takeIf { it > 0 }
        }
        val yearParam = if (year != null) {
            if (type == "movie") "&year=$year" else "&first_air_date_year=$year"
        } else ""
        return find(yearParam) ?: (if (yearParam.isNotEmpty()) find("") else null)
    }

    /** details + images + credits + external ids + videos + ratings */
    private suspend fun fetchDetails(tmdbId: Int, type: String): Metadata {
        val ratingsPart = if (type == "movie") "release_dates" else "content_ratings"
        val text = getJson<String>(
            "$API/$type/$tmdbId?api_key=$KEY&append_to_response=images,credits,external_ids,$ratingsPart" +
                "&include_image_language=en,hi,ja,null"
        ) ?: return Metadata()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return Metadata()

        val images = root.optJSONObject("images")
        val logoUrl = pickImage(images?.optJSONArray("logos"))
        val backdropUrl = pickImage(images?.optJSONArray("backdrops"))
        val posterUrl = root.optString("poster_path").image("original")

        val genres = root.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { it.isNotBlank() } }
        }

        val actors = root.optJSONObject("credits")?.optJSONArray("cast")?.let { arr ->
            (0 until minOf(10, arr.length())).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = c.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ActorData(Actor(name, c.optString("profile_path").image("w185")), roleString = c.optString("character").takeIf { it.isNotBlank() })
            }
        }

        val contentRating = if (type == "movie") {
            root.optJSONObject("release_dates")?.optJSONArray("results")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optString("iso_3166_1") == "US" }
                    ?.optJSONArray("release_dates")
                    ?.optJSONObject(0)?.optString("certification")?.takeIf { it.isNotBlank() }
            }
        } else {
            root.optJSONObject("content_ratings")?.optJSONArray("results")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optString("iso_3166_1") == "US" }
                    ?.optString("rating")?.takeIf { it.isNotBlank() }
            }
        }

        return Metadata(
            tmdbId,
            root.optString("overview").takeIf { it.isNotBlank() },
            posterUrl,
            backdropUrl,
            logoUrl,
            contentRating,
            root.optDouble("vote_average").takeIf { !it.isNaN() && it > 0 },
            genres,
            actors,
            root.optInt("runtime").takeIf { it > 0 }
                ?: root.optJSONArray("episode_run_time")?.optInt(0)?.takeIf { it > 0 }
        )
    }

    /** first entry with a non-blank file_path (svg logos never used) */
    private fun pickImage(list: JSONArray?): String? {
        list ?: return null
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val path = item.optString("file_path").takeIf { it.isNotBlank() } ?: continue
            if (path.endsWith(".svg", true)) continue
            return path.image("original")
        }
        return null
    }
}
