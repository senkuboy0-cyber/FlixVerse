package com.hdplay4u

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * HDPlay4u provider.
 *
 * Pages:
 *  - Catalog cards:  a.poster-link  (href /watch/... or /series/..., img + .poster-name)
 *  - Movie details:  /watch/ttXXXXXXX, all data in window.__PA_PLAY__
 *  - Series details: /series/ttXXXXXXX/s-SS/ep-EE (always an episode page),
 *    seasons from a.chip, episodes of one season from a.ep cards.
 *
 * Playback: the stream URL is sealed in window.__PA_PLAY__.k and unlocked by
 * Seal (proof of work + XOR). The CDN (neopulse.vip) requires the site referer.
 */
class HDPlay4uProvider : MainAPI() {
    override var mainUrl = "https://hdplay4u.tv"
    override var name = "HDPlay4u"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "?cat=latest" to "Latest Release",
        "?type=movie" to "Movie",
        "?type=series" to "Series",
        "?lang=hi" to "Hindi",
        "?tag=netflix" to "Netflix",
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )

    private fun pageUrl(data: String, page: Int): String {
        val clean = data.trimStart('/')
        return if (page <= 1) {
            "$mainUrl/$clean"
        } else {
            val sep = if (clean.contains("?")) "&" else "?"
            "$mainUrl/$clean${sep}page=$page"
        }
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers).document
        val items = doc.select("a.poster-link").mapNotNull { it.toSearchResult() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a[rel=next]") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val doc = app.get(pageUrl("?q=$q", page), headers = headers).document
        val items = doc.select("a.poster-link").mapNotNull { it.toSearchResult() }.distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a[rel=next]") != null
        return newSearchResponseList(items, hasMore)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val title = selectFirst(".poster-name")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val poster = selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
        return if (href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url, headers = headers)
        val html = res.text
        val doc = res.document
        val play = Seal.extractJson(html, "window.__PA_PLAY__")
        val item = play?.get("item")
        val tmdbId = item?.get("tmdb_id")?.takeIf { it.isInt }?.asInt()
        val isSeries = item?.get("is_series")?.takeIf { it.isBoolean }?.asBoolean(false)
            ?: url.contains("/series/")

        return if (isSeries) loadSeries(url, doc, html, item, tmdbId)
        else loadMovie(url, doc, html, item, tmdbId)
    }

    /** First "datePublished":"YYYY" from the JSON-LD blocks (TVSeries / Movie nodes come first). */
    private fun jsonLdYear(html: String): Int? =
        Regex("\"datePublished\"\\s*:\\s*\"(\\d{4})").find(html)?.groupValues?.get(1)?.toIntOrNull()

    private fun tvTypeVote(item: JsonNode?): Score? =
        item?.get("vote_average")?.takeIf { !it.isNull && it.isNumber }
            ?.asDouble()?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }

    private suspend fun loadMovie(
        url: String,
        doc: Document,
        html: String,
        item: JsonNode?,
        tmdbId: Int?
    ): LoadResponse {
        val title = item?.get("title")?.takeIf { it.isTextual }?.asText()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("h1")?.ownText()?.trim()?.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "")
            ?: "Movie"
        val year = item?.get("release_date")?.takeIf { it.isTextual }?.asText("")
            ?.take(4)?.toIntOrNull() ?: jsonLdYear(html)
        val art = HDPlay4uTmdb.artwork(tmdbId, title, year, isMovie = true)
        val recommendations = doc.select("section.related a.related-link")
            .mapNotNull { it.toRelatedResult() }.filter { it.url != url }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = item?.get("poster_url")?.takeIf { it.isTextual }?.asText()
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
            this.backgroundPosterUrl = art.backdrop
                ?: item?.get("cover_url")?.takeIf { it.isTextual }?.asText()
            this.logoUrl = art.logo
            this.plot = item?.get("overview")?.takeIf { it.isTextual }?.asText()
            this.year = year
            this.score = tvTypeVote(item)
            this.duration = item?.get("runtime_minutes")?.takeIf { it.isInt }?.asInt()
            this.recommendations = recommendations
            // Site tags and cast are intentionally not sent.
        }
    }

    private suspend fun loadSeries(
        url: String,
        doc: Document,
        html: String,
        item: JsonNode?,
        tmdbId: Int?
    ): LoadResponse {
        val showTitle = item?.get("show_title")?.takeIf { it.isTextual }?.asText()?.trim()?.ifBlank { null }
            ?: HDPlay4uTmdb.jsonLdNode(html, "TVSeries")?.get("name")?.asText()
            ?: doc.selectFirst("h1")?.ownText()?.trim()
            ?: "Series"

        val ld = HDPlay4uTmdb.jsonLdNode(html, "TVSeries")
        val year = item?.get("release_date")?.takeIf { it.isTextual }?.asText("")?.take(4)?.toIntOrNull()
            ?: ld?.get("datePublished")?.asText("")?.take(4)?.toIntOrNull()
            ?: jsonLdYear(html)
        val seriesPoster = ld?.get("image")?.takeIf { it.isArray && it.size() > 0 }?.get(0)?.asText()
        val seriesPlot = ld?.get("description")?.takeIf { it.isTextual }?.asText()

        // Seasons from the chips; episodes of each season from its first episode page.
        val chips = doc.select("a.chip[data-season]").mapNotNull { chip ->
            val season = chip.attr("data-season").toIntOrNull() ?: return@mapNotNull null
            season to fixUrlNull(chip.attr("href"))
        }.distinctBy { it.first }

        val currentSeason = item?.get("season")?.takeIf { it.isInt }?.asInt()
            ?: chips.firstOrNull()?.first ?: 1

        val seasonUrls = chips.ifEmpty { listOf(currentSeason to url) }

        val episodes = seasonUrls.amap { (season, seasonUrl) ->
            if (season == currentSeason || seasonUrl == null) {
                seasonEpisodes(doc, season)
            } else {
                runCatching {
                    seasonEpisodes(app.get(seasonUrl, headers = headers).document, season)
                }.getOrDefault(emptyList())
            }
        }.flatten()
            .sortedWith(compareBy({ it.season }, { it.episode }))
            .distinctBy { listOf(it.season, it.episode, it.data) }

        val art = HDPlay4uTmdb.artwork(tmdbId, showTitle, year, isMovie = false)

        return newTvSeriesLoadResponse(showTitle, url, TvType.TvSeries, episodes) {
            this.posterUrl = seriesPoster
                ?: item?.get("poster_url")?.takeIf { it.isTextual }?.asText()
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.plot = seriesPlot ?: item?.get("overview")?.takeIf { it.isTextual }?.asText()
            this.year = year
            this.score = tvTypeVote(item)
            this.recommendations = emptyList()
            // Site tags and cast are intentionally not sent.
        }
    }

    /** Parse the episode cards (a.ep) of one season page. */
    private fun seasonEpisodes(doc: Document, season: Int): List<Episode> {
        return doc.select("a.ep").mapNotNull { card ->
            val href = fixUrlNull(card.attr("href")) ?: return@mapNotNull null
            val ep = card.attr("data-ep").toIntOrNull()
                ?: card.selectFirst(".ep-num")?.text()?.trim()?.toIntOrNull()
                ?: return@mapNotNull null
            val cardSeason = card.attr("data-s").toIntOrNull() ?: season
            val numText = card.selectFirst(".ep-num")?.text()?.trim() ?: ""
            val name = card.selectFirst("h3")?.ownText()?.trim()?.ifBlank { null }
                ?: card.selectFirst("h3")?.text()?.trim()?.removePrefix(numText)?.trim()
                ?: "Episode $ep"
            val description = card.selectFirst("p")?.text()?.trim()?.ifBlank { null }
            val still = card.selectFirst(".ep-still")?.attr("style")
                ?.let { Regex("url\\('([^']+)'\\)").find(it)?.groupValues?.get(1) }
            newEpisode(href) {
                this.season = cardSeason
                this.episode = ep
                this.name = name
                this.description = description
                this.posterUrl = still
            }
        }
    }

    /** "More like this" cards on movie pages. */
    private fun Element.toRelatedResult(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val title = attr("aria-label")?.trim()?.ifBlank { null }
            ?: selectFirst(".related-name")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val poster = selectFirst(".related-poster img")?.attr("src")?.takeIf { it.isNotBlank() }
        return if (href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data is the HDPlay4u page URL (movie page or one series episode page).
        if (!data.startsWith("http")) return false

        val res = try {
            app.get(data, headers = headers)
        } catch (_: Exception) {
            return false
        }
        val sealed = Seal.parseK(
            Seal.extractJson(res.text, "window.__PA_PLAY__")?.get("k")
        ) ?: return false

        return try {
            val nonce = Seal.findNonce(sealed.salt, sealed.check, sealed.maxNonce)
            val entries = Seal.decrypt(sealed, nonce)
            val streamUrl = Seal.pickStreamUrl(entries) ?: return false
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = streamUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }
}
