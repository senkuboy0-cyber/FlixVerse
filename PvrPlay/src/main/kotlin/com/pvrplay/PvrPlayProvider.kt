package com.pvrplay

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import okhttp3.Interceptor

/**
 * PvrPlay provider (Next.js SSR site + TMDB ids).
 *
 * - Every content URL ends with the TMDB id; /movie/{id} and /tv/{id} are valid
 *   canonical short forms, so catalog items can be built straight from TMDB data.
 * - Details come from the site JSON APIs:
 *     /api/tmdb-detail?type=movie|tv&id={tmdbId}
 *     /api/tmdb-season?id={tmdbId}&season={n}
 *   with direct TMDB API calls as a fallback.
 * - Playback data comes from the embed backend (see PvrPlaySources).
 */
class PvrPlayProvider : MainAPI() {
    override var mainUrl = "https://dbhnmkjasgbvsdkjbskkvnskjbfckldsnckjbckjnxkjcsknxjvkjxnvcxknvku.pvrplay.fun"
    override var name = "PvrPlay"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movies" to "Movies",
        "tv-shows" to "TV Shows",
        "trending" to "Trending",
        "platform/8" to "Netflix",
        "platform/9" to "Prime Video",
        "genre/18?name=Drama" to "Drama",
    )

    init {
        // The source extractor routes cinemaos + subtitle calls through this host.
        PvrPlaySources.siteHost = mainUrl
    }

    private val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val siteHeaders = mapOf("User-Agent" to UA, "Accept" to "application/json")

    private fun node(text: String): JsonNode? = try {
        PvrPlayTmdb.mapper.readTree(text)
    } catch (_: Exception) {
        null
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (items, hasMore) = PvrPlayCatalog.catalogPage(this, request.data, page)
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search (site JSON API, paginated) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val (items, totalPages) = PvrPlayCatalog.siteSearch(this, query, page)
        return newSearchResponseList(items, items.isNotEmpty() && page < totalPages.coerceAtMost(500))
    }

    // ---------------- URL parsing ----------------

    /** Extract the trailing TMDB id from /movie/…-656908, /movie/656908, /tv/1399. */
    private fun parseUrl(url: String): Pair<Boolean, Int>? {
        val isTv = url.contains("/tv/")
        val id = Regex("(\\d+)\\s*$").find(url.substringBefore('?'))?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        if (id <= 0) return null
        return isTv to id
    }

    /**
     * Link payload passed to loadLinks.
     * tv:    tv|tmdbId|season|episode|imdb|title|year
     * movie: movie|tmdbId|imdb|title|year
     * title and year were added in v4 so HDVB can fall back to a name search when
     * a title has no imdb id; older payloads without them still parse as null.
     */
    private fun linkData(
        type: String,
        tmdbId: Int,
        season: Int?,
        episode: Int?,
        imdbId: String?,
        title: String?,
        year: Int?,
    ): String {
        val imdb = imdbId?.takeIf { it.isNotBlank() } ?: "null"
        val safeTitle = title?.replace('|', ' ')?.takeIf { it.isNotBlank() } ?: "null"
        return when (type) {
            "tv" -> "tv|$tmdbId|${season ?: 1}|${episode ?: 1}|$imdb|$safeTitle|${year ?: 0}"
            else -> "movie|$tmdbId|$imdb|$safeTitle|${year ?: 0}"
        }
    }

    // ---------------- Details ----------------

    private fun scoreOf(detail: JsonNode?): Score? =
        detail?.path("vote_average")?.takeIf { !it.isNull() && it.isNumber }
            ?.asDouble()?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }

    private fun yearOf(detail: JsonNode?): Int? =
        (detail?.path("release_date")?.asText("").orEmpty()
            .ifBlank { detail?.path("first_air_date")?.asText("").orEmpty() })
            .take(4).toIntOrNull()

    private fun posterOf(detail: JsonNode): String? =
        detail.path("poster_path").asText("")
            .takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }

    private fun titleOf(detail: JsonNode): String =
        detail.path("title").asText("").ifBlank { detail.path("name").asText("") }.trim()

    private fun plotOf(detail: JsonNode?): String? =
        detail?.path("overview")?.asText("")?.trim()?.ifBlank { null }

    private fun episodeRuntime(detail: JsonNode?): Int? {
        val n = detail?.get("episode_run_time") ?: return null
        return when {
            n.isNumber -> n.asInt()
            n.isArray && n.size() > 0 -> n.firstOrNull()?.asInt(0)
            else -> null
        }?.takeIf { it > 0 }
    }

    override suspend fun load(url: String): LoadResponse {
        val (isTv, tmdbId) = parseUrl(url) ?: throw ErrorLoadingException("No TMDB id in URL: $url")
        val kind = if (isTv) "tv" else "movie"

        val detail = try {
            node(app.get("$mainUrl/api/tmdb-detail?type=$kind&id=$tmdbId", headers = siteHeaders).text)
        } catch (_: Exception) {
            null
        }.takeIf { it != null && titleOf(it).isNotBlank() }
            ?: PvrPlayTmdb.detail(kind, tmdbId)
            ?: throw ErrorLoadingException("Failed to load details for $url")

        val title = titleOf(detail)
        val year = yearOf(detail)
        val imdbId = detail.path("imdb_id").asText("").takeIf {
            it.isNotBlank() && it.startsWith("tt")
        }

        // Backdrop and logo from TMDB images with the language preference rules.
        val art = PvrPlayTmdb.artwork(tmdbId, title, year, isMovie = !isTv)
        val backdrop = art.second.first
            ?: detail.path("backdrop_path").asText("")
                .takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/original$it" }
        val logo = art.second.second

        // "More like this" from the site detail response (same media type).
        val recommendations = detail.path("similar")
            .mapNotNull { PvrPlayCatalog.itemToSearchResult(this, it, kind) }
            .filter { it.url != url }

        return if (isTv) loadSeries(detail, title, year, tmdbId, imdbId, backdrop, logo, recommendations)
        else newMovieLoadResponse(
            title,
            url,
            TvType.Movie,
            linkData("movie", tmdbId, null, null, imdbId, title, year),
        ) {
            this.posterUrl = posterOf(detail)
            this.backgroundPosterUrl = backdrop
            this.logoUrl = logo
            this.plot = plotOf(detail)
            this.year = year
            this.score = scoreOf(detail)
            this.duration = detail.path("runtime").asInt(0).takeIf { it > 0 }
            this.recommendations = recommendations
            // Site tags and cast are intentionally not sent.
        }
    }

    private suspend fun loadSeries(
        detail: JsonNode,
        title: String,
        year: Int?,
        tmdbId: Int,
        imdbId: String?,
        backdrop: String?,
        logo: String?,
        recommendations: List<SearchResponse>,
    ): LoadResponse {
        // The site player only renders seasons from the TMDB "seasons" array
        // (specials S0 are skipped there too); the 1..count range is the fallback.
        val seasonNumbers = detail.path("seasons")
            .filter {
                it.path("season_number").asInt(-1) >= 1 && it.path("episode_count").asInt(0) > 0
            }
            .map { it.path("season_number").asInt() }
            .distinct()
            .ifEmpty { (1..detail.path("number_of_seasons").asInt(1).coerceIn(1, 100)).toList() }

        // Chunked fetch: one request per season, at most 8 at a time, so huge
        // series (hundreds of episodes per season, many seasons) do not hammer
        // the site API with dozens of concurrent calls.
        val episodes = seasonNumbers.chunked(8).amap { chunk ->
            chunk.amap { season -> seasonEpisodes(tmdbId, season, imdbId, title, year) }
        }.flatten().flatten()
            .sortedWith(compareBy({ it.season }, { it.episode }))
            .distinctBy { listOf(it.season, it.episode) }

        return newTvSeriesLoadResponse(
            title,
            "$mainUrl/tv/$tmdbId",
            TvType.TvSeries,
            episodes,
        ) {
            this.posterUrl = posterOf(detail)
            this.backgroundPosterUrl = backdrop
            this.logoUrl = logo
            this.plot = plotOf(detail)
            this.year = year
            this.score = scoreOf(detail)
            this.duration = episodeRuntime(detail)
            this.recommendations = recommendations
            // Site tags and cast are intentionally not sent.
        }
    }

    /**
     * Episodes of one season: title, description and still image per episode.
     * Site API first, direct TMDB API as fallback.
     */
    private suspend fun seasonEpisodes(
        tmdbId: Int,
        season: Int,
        imdbId: String?,
        title: String?,
        year: Int?,
    ): List<Episode> {
        val eps = try {
            node(
                app.get(
                    "$mainUrl/api/tmdb-season?id=$tmdbId&season=$season",
                    headers = siteHeaders,
                ).text
            )?.path("episodes")
        } catch (_: Exception) {
            null
        }.takeIf { it != null && it.isArray && it.size() > 0 }
            ?: PvrPlayTmdb.season("tv", tmdbId, season)?.path("episodes")
            ?: return emptyList()

        return eps.mapNotNull { ep ->
            val number = ep.path("episode_number").asInt(0)
            if (number <= 0) return@mapNotNull null
            val name = ep.path("name").asText("").trim().ifBlank { "Episode $number" }
            val description = ep.path("overview").asText("").trim().ifBlank { null }
            val still = ep.path("still_path").asText("")
                .takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w300$it" }
            // CRITICAL: newEpisode's first String parameter is named "url" in this
            // Cloudstream API version, and its default fix=true runs the payload
            // through fixUrl(), which prefixes mainUrl to every non-absolute string.
            // That turned "tv|45140|1|1|..." into "https://host/tv|45140|1|1|..." -
            // loadLinks then read type="https://…/tv", dropped season/episode and
            // every extract call answered found:false, i.e. "no link found" on
            // EVERY series episode (movies were unaffected: newMovieLoadResponse
            // takes the payload as a plain data argument). The initializer runs
            // AFTER that mangling, so re-pinning Episode.data here fixes it.
            val payload = linkData("tv", tmdbId, season, number, imdbId, title, year)
            newEpisode(payload) {
                this.data = payload
                this.season = season
                this.episode = number
                this.name = name
                this.description = description
                this.posterUrl = still
            }
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        // v6-and-older episodes stored the payload through newEpisode's fixUrl, so
        // old "continue watching" entries still arrive as "https://host/tv|45140|...".
        // Strip the legacy host prefix from the type token so those keep playing.
        val type = parts.getOrNull(0)
            ?.let { if (it.startsWith("http")) it.substringAfterLast('/') else it }
            ?: return false
        val tmdbId = parts.getOrNull(1)?.toIntOrNull() ?: return false
        if (tmdbId <= 0) return false

        val tv = type == "tv"
        val season = parts.getOrNull(2)?.toIntOrNull()
        val episode = parts.getOrNull(3)?.toIntOrNull()
        // tv: tv|tmdbId|season|episode|imdb|title|year  movie: movie|tmdbId|imdb|title|year
        // Older payloads without title/year still load (they simply parse as null).
        val imdbId = parts.getOrNull(if (tv) 4 else 2)?.takeIf {
            it.isNotBlank() && it != "null"
        }
        val title = parts.getOrNull(if (tv) 5 else 3)?.takeIf {
            it.isNotBlank() && it != "null"
        }
        val year = parts.getOrNull(if (tv) 6 else 4)?.toIntOrNull()?.takeIf { it > 0 }

        val referer = PvrPlaySources.playerReferer(tmdbId, season, episode)

        // The player page mints a signed extract ticket per title/episode and adds
        // it to every extract call; cached 10 min. All extractors run in PARALLEL
        // (the site fires them all at once and merges the results - a sequential
        // MovieBox -> HDVB -> CineVerse chain let one slow scrape starve the rest,
        // which left long-running series with "no link found").
        val ticket = runCatching { PvrPlaySources.playerTicket(tmdbId, season, episode) }.getOrNull()

        var found = false
        val seen = HashSet<String>()

        suspend fun emitList(sources: List<PvrPlaySources.SrcItem>) {
            for (src in sources) {
                val resolved = if (src.type.equals("streamtape", true)) {
                    runCatching {
                        PvrPlaySources.resolveStreamtape(src, type, tmdbId, season, episode, ticket, referer)
                    }.getOrNull()
                } else src
                if (resolved == null) continue
                // Dedupe on the FINAL url only. Deduping the raw url first and then
                // adding the resolved url again swallowed every non-streamtape
                // source: resolved == src there, so the second seen.add hit the
                // same key, returned false and NOTHING was emitted - every title
                // (movies included) reported "no link found".
                if (!seen.add(resolved.url)) continue
                found = true
                runCatching {
                    PvrPlaySources.emit(resolved, referer, callback, subtitleCallback)
                }
            }
        }

        suspend fun runWave() {
            coroutineScope {
                // Single consumer: callbacks are only touched from one coroutine.
                val results = Channel<List<PvrPlaySources.SrcItem>>(Channel.UNLIMITED)
                val collector = launch {
                    for (item in results) emitList(item)
                }
                val producers = buildList {
                    // Gated-title pass activation (fire and forget, like the player).
                    add(launch {
                        runCatching { PvrPlaySources.embedPass(ticket, type, tmdbId, season, episode) }
                    })
                    add(launch {
                        results.send(runCatching {
                            PvrPlaySources.cinemaos(type, tmdbId, season, episode, imdbId, title, year, ticket, referer)
                        }.getOrDefault(emptyList()))
                    })
                    add(launch {
                        results.send(runCatching {
                            PvrPlaySources.movieboxApi(type, tmdbId, season, episode, imdbId, title, year, ticket, referer)
                        }.getOrDefault(emptyList()))
                    })
                    add(launch {
                        results.send(runCatching {
                            PvrPlaySources.jsonExtract(
                                "cineverse-extract",
                                PvrPlaySources.params(
                                    "type" to type, "tmdb_id" to tmdbId,
                                    "season" to if (tv) season else null,
                                    "episode" to if (tv) episode else null,
                                    "t" to ticket,
                                ),
                                referer,
                            )
                        }.getOrDefault(emptyList()))
                    })
                    add(launch {
                        results.send(runCatching {
                            PvrPlaySources.jsonExtract(
                                "stream",
                                PvrPlaySources.params(
                                    "type" to type, "tmdb_id" to tmdbId,
                                    "season" to if (tv) season else null,
                                    "episode" to if (tv) episode else null,
                                    "t" to ticket,
                                ),
                                referer,
                            )
                        }.getOrDefault(emptyList()))
                    })
                    add(launch {
                        results.send(runCatching {
                            PvrPlaySources.jsonExtract(
                                "vidrift-extract",
                                PvrPlaySources.params(
                                    "type" to type, "tmdb_id" to tmdbId, "mode" to "client",
                                    "season" to if (tv) season else null,
                                    "episode" to if (tv) episode else null,
                                    "t" to ticket,
                                ),
                                referer,
                            )
                        }.getOrDefault(emptyList()))
                    })
                    add(launch {
                        results.send(runCatching {
                            PvrPlaySources.jsonExtract(
                                "vsx-extract",
                                PvrPlaySources.params(
                                    "type" to type, "tmdb_id" to tmdbId,
                                    "season" to if (tv) season else null,
                                    "episode" to if (tv) episode else null,
                                    "t" to ticket,
                                ),
                                referer,
                            )
                        }.getOrDefault(emptyList()))
                    })
                    if (!title.isNullOrBlank()) {
                        add(launch {
                            results.send(runCatching {
                                PvrPlaySources.jsonExtract(
                                    "animesalt-extract",
                                    PvrPlaySources.params(
                                        "type" to type, "tmdb_id" to tmdbId, "title" to title,
                                        "season" to if (tv) season else null,
                                        "episode" to if (tv) episode else null,
                                        "t" to ticket,
                                    ),
                                    referer,
                                )
                            }.getOrDefault(emptyList()))
                        })
                    }
                    add(launch {
                        runCatching {
                            PvrPlaySources.hdvb(
                                type, tmdbId, season, episode, imdbId, title, year, ticket, referer,
                            ) { srcs -> results.send(srcs) }
                        }
                    })
                }
                producers.joinAll()
                results.close()
                collector.join()
            }
        }

        runCatching { runWave() }

        // The site keeps retrying every few seconds while it shows "Still
        // searching..."; do one retry wave of the cheap endpoints when the first
        // wave came back empty (the first cinemaos request can lose a server-side
        // scrape race and answer with only {done:true}).
        if (!found) {
            kotlinx.coroutines.delay(4_000)
            runCatching {
                coroutineScope {
                    val results = Channel<List<PvrPlaySources.SrcItem>>(Channel.UNLIMITED)
                    val collector = launch {
                        for (item in results) emitList(item)
                    }
                    val q = PvrPlaySources.params(
                        "type" to type, "tmdb_id" to tmdbId,
                        "season" to if (tv) season else null,
                        "episode" to if (tv) episode else null,
                        "t" to ticket,
                    )
                    val producers = buildList {
                        add(launch {
                            results.send(runCatching {
                                PvrPlaySources.cinemaos(type, tmdbId, season, episode, imdbId, title, year, ticket, referer)
                            }.getOrDefault(emptyList()))
                        })
                        add(launch {
                            results.send(runCatching {
                                PvrPlaySources.jsonExtract("cineverse-extract", q, referer, attempts = 1)
                            }.getOrDefault(emptyList()))
                        })
                        add(launch {
                            results.send(runCatching {
                                PvrPlaySources.jsonExtract("stream", q, referer, attempts = 1)
                            }.getOrDefault(emptyList()))
                        })
                        add(launch {
                            results.send(runCatching {
                                PvrPlaySources.jsonExtract("vidrift-extract", "$q&mode=client", referer, attempts = 1)
                            }.getOrDefault(emptyList()))
                        })
                        if (!title.isNullOrBlank()) {
                            add(launch {
                                results.send(runCatching {
                                    PvrPlaySources.jsonExtract(
                                        "animesalt-extract",
                                        PvrPlaySources.params(
                                            "type" to type, "tmdb_id" to tmdbId, "title" to title,
                                            "season" to if (tv) season else null,
                                            "episode" to if (tv) episode else null,
                                            "t" to ticket,
                                        ),
                                        referer,
                                        attempts = 1,
                                    )
                                }.getOrDefault(emptyList()))
                            })
                        }
                    }
                    producers.joinAll()
                    results.close()
                    collector.join()
                }
            }
        }

        return found
    }

    /**
     * The MovieBox mp4 CDN (hakunaymatata.com) answers direct files with an
     * unquoted Content-Disposition filename; some titles make the player abort
     * with ERR_RESPONSE_HEADERS_MULTIPLE_CONTENT_DISPOSITION. Same workaround
     * as the other providers in this repo: drop the header for mp4 links.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        if (extractorLink.type != ExtractorLinkType.VIDEO ||
            !extractorLink.url.contains("hakunaymatata.com")
        ) return null
        return Interceptor { chain ->
            chain.proceed(chain.request()).newBuilder().removeHeader("Content-Disposition").build()
        }
    }
}
