package com.fibwatch

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.abs

/** Everything loadLinks needs: the site of the network + the video_id on it. */
data class VideoRef(val site: String, val videoId: String)

// ===================== TMDB models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
private data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class TmdbImagesResponse(
    val posters: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
    val logos: List<TmdbImageItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class TmdbDetails(val overview: String? = null)

/** Everything TMDB adds to one Fibwatch item: poster, backdrop, logo, overview. */
data class TmdbArtwork(
    val id: Int? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    val overview: String? = null,
)

/**
 * TMDB helper.
 *
 * Api key policy: KEYS[0] serves the details page only; the remaining keys
 * serve every list lookup, with each main page category pinned to one fixed
 * key (CATEGORY_KEYS) and search / recommendations rotating round-robin.
 *
 * Titles: the site decorates names with audio / source noise, e.g.
 * "King (2026) Hindi HQ HDTC" or "(HD) King (2026) Hindi HQ HDTC".
 * displayTitle() cleans that for the app UI, cleanTitle() builds the TMDB
 * query. The "(YYYY)" bracket is the anchor: everything after it is cut,
 * bracket groups without a year ("(HD)", "[1080p]") are dropped and can never
 * be mistaken for the anchor. Titles without a year are cut at the first
 * episode marker or audio/source tag word instead.
 *
 * Search ladder, run on the primary kind and again on the other kind when it
 * dead-ends: (1) exact-name results of the name + year search
 * (primary_release_year / first_air_date_year), then of the plain name
 * search; a result whose title / name / original_title / original_name is
 * not exactly the cleaned name (case and spacing ignored) is discarded even
 * when its year matches. Final pick among the name matches: exact year, then
 * +/-1 year, then the only name match. (2) A search that returns exactly ONE
 * result in total is trusted even when the name differs - that is the
 * translated-title case, e.g. "Sultan Salahuddin Ayyubi" only exists on TMDB
 * as "Saladin: The Conquerer of Jerusalem" ("Kudüs Fatihi: Selahaddin
 * Eyyubi"). Otherwise nothing from TMDB.
 *
 * Artwork language priority - poster: en, hi, bn, any;
 * backdrop: no language, en, hi, bn, any; logo: en, no language, hi, bn, any
 * (svg logos are skipped). The details lookup also returns the TMDB overview.
 */
private object FibwatchTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val KEYS = listOf(
        "1865f43a0549ca50d341dd9ab8b29f49",
        "0cf86c54213b53cde3a962cefaa89d90",
        "64b1eeffc3a44a2c809efd22c9f02e13",
        "3b0fa3c43dea59ff255ee83f04849655",
    )

    /** Api key reserved for the details page lookups only. */
    val DETAIL_KEY = KEYS.first()

    /** Every key that is not the details key serves the list lookups. */
    private val LIST_KEYS = KEYS.drop(1)

    /**
     * Each main page category is pinned to one fixed list key (two categories
     * share a key). Unknown names fall back to the round-robin below.
     */
    private val CATEGORY_KEYS = mapOf(
        "Bangli-Kolkata Movies" to LIST_KEYS[0],
        "Bangla Dubbed" to LIST_KEYS[1],
        "Webseries" to LIST_KEYS[2],
        "Hindi Movies" to LIST_KEYS[0],
        "Hindi-Dubbed Movies" to LIST_KEYS[1],
        "Drama" to LIST_KEYS[2],
    )

    private val listKeyIndex = java.util.concurrent.atomic.AtomicInteger(0)

    /** Round-robin over the list keys - search, recommendations and unknown categories. */
    fun nextListKey(): String =
        LIST_KEYS[Math.floorMod(listKeyIndex.getAndIncrement(), LIST_KEYS.size)]

    /** The fixed list key of one main page category. */
    fun keyForCategory(category: String): String = CATEGORY_KEYS[category] ?: nextListKey()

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

    /** The "(2026)" year bracket - the anchor every title cut runs on. */
    private val YEAR_PAREN = Regex("""\((\d{4})\)""")

    /** Any (...) or [...] group that does not hold the 4-digit year. */
    private val NON_YEAR_GROUP = Regex("""\((?!\d{4}\))[^)]*\)|\[[^\]]*\]""")

    /** Any bracket group at all. */
    private val GROUP_RE = Regex("""\([^)]*\)|\[[^\]]*\]""")

    private val WHITESPACE = Regex("""\s+""")

    /** true when the title carries an episode / season marker -> a series item. */
    fun looksLikeSeries(siteTitle: String): Boolean = EPISODE_MARK.containsMatchIn(siteTitle)

    /** "(2026)" of a site title, or null. */
    fun titleYear(siteTitle: String): Int? =
        YEAR_PAREN.find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()

    /** collapse whitespace and drop dangling separators */
    private fun squeeze(s: String): String =
        s.replace(WHITESPACE, " ").trim().trim('-', ':').trim()

    /**
     * The title shown in the app. Everything after the "(YYYY)" bracket is cut;
     * decoration groups without a year are dropped instead of being mistaken
     * for the cut point:
     *   "King (2026) Hindi HQ HDTC"            -> "King (2026)"
     *   "(HD) King (2026) Hindi HQ HDTC"       -> "King (2026)"   ("(HD)" is not a year)
     *   "Dark (2019) S02E07 Dual Audio WEB-DL" -> "Dark (2019)"
     * Titles without a year are cut at the first episode marker / tag word.
     */
    fun displayTitle(siteTitle: String): String {
        val yearMatch = YEAR_PAREN.find(siteTitle)
        if (yearMatch != null) {
            // keep everything up to and including the year bracket
            val head = siteTitle.substring(0, yearMatch.range.last + 1)
            val name = squeeze(head.replace(NON_YEAR_GROUP, " "))
            // the name must carry text besides the year itself - "(2026) Name"
            // has its year in front, so it takes the year-less path below
            if (name.isNotBlank() && name.replace(YEAR_PAREN, "").trim().isNotBlank()) return name
        }
        // no usable year bracket: cut at the first episode marker / tag word
        val cut = listOfNotNull(
            EPISODE_MARK.find(siteTitle)?.range?.first,
            TAG_WORD.find(siteTitle)?.range?.first,
        ).minOrNull() ?: siteTitle.length
        val name = squeeze(siteTitle.substring(0, cut).replace(GROUP_RE, " "))
        return name.ifBlank { siteTitle.trim() }
    }

    /**
     * The clean name + year used for the TMDB query only.
     * "(HD) King (2026) Hindi HQ HDTC"                 -> ("King", 2026)
     * "Dark (2019) S02E07 Dual Audio [Hindi-English] WEB-DL" -> ("Dark", 2019)
     */
    fun cleanTitle(siteTitle: String): Pair<String, Int?> {
        val year = titleYear(siteTitle)
        val name = squeeze(displayTitle(siteTitle).replace(YEAR_PAREN, " "))
        if (name.isNotBlank()) return name to year
        // nothing survived the cleaning -> query with the full title without any (...) / [...] groups
        val fallback = squeeze(siteTitle.replace(GROUP_RE, " "))
        return (fallback.ifBlank { siteTitle.trim() }) to year
    }

    private fun norm(s: String?): String? = s?.trim()?.replace(WHITESPACE, " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    /** exact name match (case and spacing ignored) against any of the result's names */
    private fun TmdbSearchItem.sameName(cleanedName: String): Boolean {
        val wanted = norm(cleanedName) ?: return false
        return listOf(title, name, originalTitle, originalName).any { norm(it) == wanted }
    }

    /** language priority pick out of one image list; falls back to any entry. */
    private fun pick(list: List<TmdbImageItem>?, order: List<String?>, skipSvg: Boolean = false): String? {
        val items = list.orEmpty()
            .filter { !it.filePath.isNullOrBlank() }
            .filter { !skipSvg || !it.filePath!!.endsWith(".svg", ignoreCase = true) }
        if (items.isEmpty()) return null
        val chosen = order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
        return (chosen ?: items.first()).filePath?.let { "$IMG$it" }
    }

    /**
     * TMDB lookup for one site title.
     *
     * `key` picks the api key - the details page runs on its dedicated key,
     * list lookups on their category keys. `preferSeries` tells the ladder
     * which kind to search first (the main page sections know it, the details
     * page knows it from the episode switchers); null falls back to the
     * episode markers of the title. When the primary kind dead-ends the other
     * kind runs through the same ladder, because a series without episode
     * markers would otherwise be searched as a movie and vice versa.
     * withOverview also pulls the TMDB description (details page only).
     * Returns empty artwork when both kinds come up empty.
     */
    suspend fun artwork(
        siteTitle: String,
        preferSeries: Boolean?,
        key: String,
        withOverview: Boolean = false,
    ): TmdbArtwork {
        return try {
            val (name, year) = cleanTitle(siteTitle)
            if (name.isBlank()) return TmdbArtwork()

            val query = URLEncoder.encode(name, "UTF-8")

            /** raw (unfiltered) search results of one kind */
            suspend fun rawSearch(kind: String, extra: String): List<TmdbSearchItem> =
                runCatching {
                    mapper.readValue<TmdbSearchResponse>(
                        app.get("$API/search/$kind?api_key=$key&query=$query$extra").text
                    )
                }.getOrNull()?.results.orEmpty().filter { it.id != null }

            /**
             * Matching ladder on one kind; null = dead end.
             * 1. exact-name matches of the name + year search, then - when
             *    that has none, the year filter hides dubs whose site year is
             *    the dub year - of the plain name search; pick among them:
             *    exact year, +/-1 year, the only one
             * 2. exactly one raw result in total -> trust it (translated
             *    title, e.g. "Sultan Salahuddin Ayyubi" = "Saladin: The
             *    Conquerer of Jerusalem"); the cross-kind retry additionally
             *    demands the result near the site year, so a lone same-named
             *    entry from decades ago is not mistaken for a dub
             */
            suspend fun ladder(kind: String, maxSingleYearDrift: Int): TmdbSearchItem? {
                val yearParam =
                    if (kind == "movie") "primary_release_year" else "first_air_date_year"
                val withYear =
                    if (year != null) rawSearch(kind, "&$yearParam=$year") else emptyList()
                val withoutYear = rawSearch(kind, "")

                val byNameWithYear = withYear.filter { it.sameName(name) }
                val byName = if (byNameWithYear.isNotEmpty()) byNameWithYear
                else withoutYear.filter { it.sameName(name) }
                val strict = if (byName.isEmpty()) {
                    null
                } else if (year != null) {
                    byName.firstOrNull { it.year() == year }
                        ?: byName.firstOrNull { m -> m.year()?.let { abs(it - year) <= 1 } == true }
                        ?: byName.singleOrNull()
                } else {
                    byName.singleOrNull()
                }
                if (strict != null) return strict

                val single = withYear.singleOrNull() ?: withoutYear.singleOrNull() ?: return null
                val drift = if (year == null) 0 else single.year()?.let { abs(it - year) }
                return if (drift == null || drift <= maxSingleYearDrift) single else null
            }

            val primary = when (preferSeries) {
                true -> "tv"
                false -> "movie"
                null -> if (looksLikeSeries(siteTitle)) "tv" else "movie"
            }
            val secondary = if (primary == "tv") "movie" else "tv"
            val (kind, match) = (
                ladder(primary, Int.MAX_VALUE)?.let { primary to it }
                    ?: ladder(secondary, 5)?.let { secondary to it }
                    ) ?: return TmdbArtwork()

            val images = runCatching {
                mapper.readValue<TmdbImagesResponse>(
                    app.get("$API/$kind/${match.id}/images?api_key=$key").text
                )
            }.getOrNull()

            val overview = if (withOverview) {
                runCatching {
                    mapper.readValue<TmdbDetails>(
                        app.get("$API/$kind/${match.id}?api_key=$key").text
                    ).overview
                }.getOrNull()?.takeIf { it.isNotBlank() }
            } else null

            if (images == null && overview == null) return TmdbArtwork(match.id)

            TmdbArtwork(
                match.id,
                poster = pick(images?.posters, listOf("en", "hi", "bn", null)),
                backdrop = pick(images?.backdrops, listOf(null, "en", "hi", "bn")),
                logo = pick(images?.logos, listOf("en", null, "hi", "bn"), skipSvg = true),
                overview = overview,
            )
        } catch (_: Exception) {
            TmdbArtwork()
        }
    }
}

/**
 * Fibwatch (fibwatch.art) - movies, webseries and natok of the Bangla / Hindi
 * library, plus the network's Drama site (fibdrama.top). Content comes from
 * the same private API the official Android app uses (form POSTs +
 * server_key); every site answers on several mirrors, see FibwatchApi.
 *
 * Sections are the six requested categories; fibdrama powers the Drama section.
 * Site titles carry audio / source noise - displayTitle() cleans them for the
 * UI everywhere (main page, search, details, recommendations); the full site
 * title still rides along in the detail url for the TMDB lookup.
 * TMDB supplies the posters on the main page / search / recommendations and
 * poster + backdrop + logo + description on the details page - anything TMDB
 * does not deliver falls back to the site's own thumbnail / description.
 * Every image also carries the site Referer: the fibwatch image CDN answers
 * 403 without it, TMDB and the fibdrama CDN accept anything.
 */
class FibwatchProvider : MainAPI() {
    override var mainUrl = "https://fibwatch.art"
    override var name = "Fibwatch"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    // section data = "siteId|categoryKey"
    override val mainPage = mainPageOf(
        "fibwatch|1" to "Bangli-Kolkata Movies",
        "fibwatch|852" to "Bangla Dubbed",
        "fibwatch|3" to "Webseries",
        "fibwatch|4" to "Hindi Movies",
        "fibwatch|5" to "Hindi-Dubbed Movies",
        "fibdrama|1" to "Drama",
    )

    /** AsianDrama for the drama site, TvSeries everywhere else. */
    private fun seriesType(site: FibSite): TvType =
        if (site.id == FibwatchApi.FIBDRAMA.id) TvType.AsianDrama else TvType.TvSeries

    /**
     * Which kind of content a main page section holds - steers the TMDB search.
     * "Bangla Dubbed" mixes movies and series, so it stays null (episode-marker
     * guess plus the cross-kind retry).
     */
    private val sectionSeriesHint = mapOf(
        "Bangli-Kolkata Movies" to false,
        "Bangla Dubbed" to null,
        "Webseries" to true,
        "Hindi Movies" to false,
        "Hindi-Dubbed Movies" to false,
        "Drama" to true,
    )

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (siteId, category) = request.data.split("|", limit = 2)
        val site = FibwatchApi.siteById(siteId)
        val data = runCatching { FibwatchApi.listCategory(site, category, page) }.getOrNull()

        val items = data?.items.orEmpty()
            .filter { !it.videoId.isNullOrBlank() && !it.title.isNullOrBlank() }
        // this category always runs on its own TMDB key and its section tells
        // the search which kind to look for; poster falls back to the site thumbnail
        val key = FibwatchTmdb.keyForCategory(request.name)
        val hint = sectionSeriesHint[request.name]
        val art = items.amap { FibwatchTmdb.artwork(it.title!!, hint, key) }
        val list = items.mapIndexedNotNull { i, item -> item.toSearch(site, art.getOrNull(i)?.poster) }

        val hasMore = list.isNotEmpty() && (data?.pages ?: 0) > page
        return newHomePageResponse(HomePageList(request.name, list), hasMore)
    }

    // ---------------- Search ----------------

    /** Both sites of the network are searched and the results merged page by page. */
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = FibwatchApi.SITES.amap { site ->
            site to runCatching { FibwatchApi.search(site, query, page) }.getOrNull()
        }
        val items = data.flatMap { (site, d) ->
            d?.items.orEmpty()
                .filter { !it.videoId.isNullOrBlank() && !it.title.isNullOrBlank() }
                .map { site to it }
        }
        // search results span categories, so their lookups rotate over the
        // list keys and the kind comes from the episode markers alone
        val art = items.amap { (_, item) ->
            FibwatchTmdb.artwork(item.title!!, null, FibwatchTmdb.nextListKey())
        }
        val list = items.mapIndexedNotNull { i, (site, item) ->
            item.toSearch(site, art.getOrNull(i)?.poster)
        }.distinctBy { it.url }

        val hasMore = data.any { (_, d) -> (d?.pages ?: 0) > page } && list.isNotEmpty()
        return newSearchResponseList(list, hasMore)
    }

    /**
     * Detail url: "$mainUrl/watch/{siteId}/{videoId}?t={full site title}".
     * It starts with http so CloudStream's url fixing never touches it, and the
     * original title rides along so the details page can run its own TMDB
     * lookup on the uncut name.
     */
    private fun detailUrl(site: FibSite, videoId: String, title: String): String =
        "$mainUrl/watch/${site.id}/$videoId?t=" + URLEncoder.encode(title, "UTF-8")

    private fun FeedItem.toSearch(site: FibSite, tmdbPoster: String?): SearchResponse? {
        val videoId = videoId?.trim().orEmpty().ifBlank { return null }
        val fullTitle = title?.trim().orEmpty().ifBlank { return null }
        val url = detailUrl(site, videoId, fullTitle)
        val poster = tmdbPoster ?: thumbnail?.takeIf { it.isNotBlank() }
        val shownTitle = FibwatchTmdb.displayTitle(fullTitle)
        val year = FibwatchTmdb.titleYear(fullTitle)
        // the site Referer unlocks the site CDN thumbnails; TMDB ignores
        // headers, so the same map fits both artwork sources
        val headers = site.refererHeaders()
        return if (FibwatchTmdb.looksLikeSeries(fullTitle)) {
            newTvSeriesSearchResponse(shownTitle, url, seriesType(site)) {
                this.posterUrl = poster
                this.posterHeaders = headers
                this.year = year
            }
        } else {
            newMovieSearchResponse(shownTitle, url, TvType.Movie) {
                this.posterUrl = poster
                this.posterHeaders = headers
                this.year = year
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val match = Regex("""/watch/([a-z]+)/([A-Za-z0-9]+)""").find(url)
            ?: error("Not a Fibwatch detail url: $url")
        val site = FibwatchApi.siteById(match.groupValues[1])
        val videoId = match.groupValues[2]
        val listTitle = runCatching {
            URLDecoder.decode(Regex("[?&]t=(.*)$").find(url)?.groupValues?.get(1).orEmpty(), "UTF-8")
        }.getOrDefault("")

        val video = FibwatchApi.video(site, videoId) ?: error("Video not found")

        // full site title for the TMDB lookup; the shown title is cleaned below
        val fullTitle = listTitle.ifBlank {
            video.title?.trim().orEmpty().ifBlank { "Video $videoId" }
        }
        val shownTitle = FibwatchTmdb.displayTitle(fullTitle)
        val sitePlot = video.description?.trim()?.takeIf { it.isNotBlank() && it != video.title }
        val sitePoster = video.thumbnail?.takeIf { it.isNotBlank() }

        // recommendations rotate over the list keys and carry their own TMDB posters
        val related = video.related.orEmpty()
            .filter { !it.videoId.isNullOrBlank() && !it.title.isNullOrBlank() }
        val relatedArt = related.amap {
            FibwatchTmdb.artwork(it.title!!, null, FibwatchTmdb.nextListKey())
        }
        val recs = related.mapIndexedNotNull { i, item ->
            item.toSearch(site, relatedArt.getOrNull(i)?.poster)
        }.filter { it.url != url }

        // episodes from the switcher (empty for movies)
        val episodes = parseEpisodes(
            runCatching { FibwatchApi.switchers(site, videoId) }.getOrNull()?.episodes.orEmpty()
        )
        val isSeries = episodes.isNotEmpty() || FibwatchTmdb.looksLikeSeries(fullTitle)

        // details run on the dedicated key and also pull the TMDB description;
        // anything TMDB does not deliver falls back to the site's own assets,
        // and every image carries the site Referer (CDN hotlink protection)
        val art = FibwatchTmdb.artwork(fullTitle, isSeries, FibwatchTmdb.DETAIL_KEY, withOverview = true)
        val poster = art.poster ?: sitePoster
        val background = art.backdrop ?: sitePoster
        val plot = art.overview ?: sitePlot
        val year = FibwatchTmdb.titleYear(fullTitle)
        val headers = site.refererHeaders()

        if (episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(
                shownTitle, url, seriesType(site),
                episodes.map { ep ->
                    newEpisode(VideoRef(site.id, ep.videoId).toJson()) {
                        this.season = ep.season
                        this.episode = ep.episode
                        this.name = ep.name
                    }
                },
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.logoUrl = art.logo
                this.posterHeaders = headers
                this.year = year
                this.plot = plot
                this.recommendations = recs
            }
        }

        return newMovieLoadResponse(shownTitle, url, TvType.Movie, VideoRef(site.id, videoId).toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.logoUrl = art.logo
            this.posterHeaders = headers
            this.year = year
            this.plot = plot
            this.recommendations = recs
        }
    }

    /** One entry of the episode switcher after parsing. */
    private data class EpisodeEntry(
        val season: Int,
        val episode: Int,
        /** set only for packs, e.g. "E01-E05" or the raw season-pack label */
        val name: String?,
        val videoId: String,
    )

    /**
     * Switcher labels come in four shapes (live tested):
     *   "S01E10"      -> season 1, episode 10
     *   "E01"         -> season 1, episode 1
     *   "E01-05"      -> season 1, one pack holding episodes 1-5 (kept as a single entry)
     *   "S01 Bengali" -> a whole-season pack; kept only when that season has no single episodes,
     *                    so "Dark S03 English" still shows while S01/S02 packs stay hidden
     */
    private fun parseEpisodes(switchers: List<Switcher>): List<EpisodeEntry> {
        val singles = ArrayList<EpisodeEntry>()
        val seasonPacks = ArrayList<EpisodeEntry>()
        for (sw in switchers) {
            val label = sw.label?.trim().orEmpty()
            val vid = sw.videoId?.trim().orEmpty()
            if (vid.isBlank()) continue

            val sxxexx = Regex("""S(\d{1,2})\s?E(\d{1,4})""", RegexOption.IGNORE_CASE).find(label)
            val exx = Regex("""^E(\d{1,3})(?:\s?-\s?(\d{1,3}))?$""", RegexOption.IGNORE_CASE).find(label)
            val sxx = Regex("""^S(\d{1,2})\b""", RegexOption.IGNORE_CASE).find(label)
            when {
                sxxexx != null -> singles.add(
                    EpisodeEntry(sxxexx.groupValues[1].toInt(), sxxexx.groupValues[2].toInt(), null, vid)
                )

                exx != null -> {
                    val start = exx.groupValues[1].toInt()
                    val end = exx.groupValues[2].toIntOrNull()
                    val name = if (end != null && end > start) "E%02d-E%02d".format(start, end) else null
                    singles.add(EpisodeEntry(1, start, name, vid))
                }

                sxx != null -> seasonPacks.add(EpisodeEntry(sxx.groupValues[1].toInt(), 1, label, vid))
            }
        }
        val seasonsWithSingles = singles.mapTo(HashSet()) { it.season }
        return (singles + seasonPacks.filter { it.season !in seasonsWithSingles })
            .distinctBy { it.season to it.episode }
            .sortedWith(compareBy({ it.season }, { it.episode }))
    }

    // ---------------- Links ----------------

    /**
     * data = VideoRef json. Every quality of the video is its own video_id on the
     * server (type=app_switchers), so each quality resolves to its own direct file.
     * Without qualities the video_id itself is resolved once.
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val ref = runCatching { parseJson<VideoRef>(data) }.getOrNull() ?: return false
        val site = FibwatchApi.siteById(ref.site)

        val qualities = runCatching { FibwatchApi.switchers(site, ref.videoId) }.getOrNull()
            ?.qualities.orEmpty()
            .filter { !it.videoId.isNullOrBlank() && !it.label.isNullOrBlank() }
            .map { it.label!! to it.videoId!! }

        val variants: List<Pair<String?, String>> =
            if (qualities.isNotEmpty()) qualities else listOf(null to ref.videoId)

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        variants.amap { (label, videoId) ->
            runCatching {
                val video = FibwatchApi.video(site, videoId) ?: return@runCatching
                if (!video.gate.isNullOrBlank()) return@runCatching  // locked behind the watch page

                val file = video.url?.takeIf { it.isNotBlank() }
                    ?: video.downloadUrl?.takeIf { it.isNotBlank() }
                    ?: return@runCatching

                video.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                    runCatching { subtitleCallback(SubtitleFile("Subtitle", sub)) }
                }

                val qualityLabel = label ?: qualityFromTitle(video.title) ?: "Video"
                // brackets in the file name are percent-encoded; plain clients accept that
                val safeUrl = file.replace("[", "%5B").replace("]", "%5D")
                if (seenUrls.add(safeUrl)) {
                    callback(
                        newExtractorLink(
                            "Fibwatch", "Fibwatch · $qualityLabel", safeUrl, ExtractorLinkType.VIDEO,
                        ) {
                            this.quality = getQualityFromName(qualityLabel)
                            // the main fibwatch CDN (zertgb.b-cdn.net) needs this referer;
                            // every other CDN of the network accepts it too (live tested)
                            this.headers = mapOf(
                                "Referer" to FibwatchApi.PLAY_REFERER,
                                "User-Agent" to FibwatchApi.PLAYER_UA,
                            )
                        }
                    )
                }
            }
        }
        return true
    }

    /** trailing quality of a video title, e.g. "... WEB-DL 1080P" -> "1080P" */
    private fun qualityFromTitle(title: String?): String? {
        title ?: return null
        return Regex("""(2160p|1440p|1080p|720p|576p|480p|360p)\s*$""", RegexOption.IGNORE_CASE)
            .find(title)?.groupValues?.get(1)
    }
}
