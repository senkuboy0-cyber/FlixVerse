package com.dramanest

/**
 * EmbedBuilder turns one title's TMDB coordinates (id, movie/tv, season,
 * episode) into the player embed urls this extension can resolve.
 *
 * Every entry pairs a human readable label with the embed url that the
 * matching extractor in Extractor.kt understands:
 *
 *  - VidZee:    one embed per language server (sr = 7 Hindi, 8 Bengali,
 *               3 / 5 English); the player resolves by TMDB id.
 *  - Bingr:     watch page per title; the sealed payload inside carries the
 *               server list (Prism / Flux / ... incl. multi-audio lanes).
 *  - Way2Movies: scraper api entry; the extractor fans out over the
 *               server ids and returns direct multi-audio MP4 files.
 *  - Vumeto:    embed page; resolved through the player's own
 *               /_player/resolve api with a per-embed session.
 *  - VidGold:   embed page; the JSON api beside it serves seven lanes plus
 *               a dubbed-audio catalog (/vd/v1/<key>/langs).
 *  - Vidora:    player page; the content edge (Aphrodite) and the Prism
 *               lane behind it resolve by TMDB id.
 *  - Vidbolt:   embed page whose one-time token unlocks the per-server
 *               resolve api.
 *  - Vidrift:   embed page with a playback token for the provider cascade
 *               (Orion / Vela / Atlas / Titan / Lyra ...).
 *
 * The url is the only contract: the extractors re-parse the TMDB id,
 * season and episode out of it, so loadLinks just forwards each entry.
 */
object EmbedBuilder {

    /** One player url: a display label plus the embed url itself. */
    data class Embed(
        val label: String,
        val url: String
    )

    // ── player endpoints ─────────────────────────────────────────
    private const val VIDZEE = "https://player.vidzee.wtf"
    private const val BINGR = "https://bingr.st"
    private const val WAY2MOVIES = "https://scraper.way2movies.fun"
    private const val VUMETO = "https://player.vumeto.live"
    private const val VIDGOLD = "https://player.vidgold.net"
    private const val VIDORA = "https://vidora.ac"
    private const val VIDBOLT = "https://vidbolt.st"
    private const val VIDRIFT = "https://embed.vidrift.net"

    /** the embed origin the Vumeto player expects as its parent */
    private const val VUMETO_PARENT = "https://vumeto.live"

    /**
     * VidZee language servers: sr parameter -> display label. The Hindi and
     * Bengali dub servers first, the English ones after them.
     */
    private val VIDZEE_SERVERS = listOf(
        "7" to "Hindi",
        "8" to "Bengali",
        "3" to "English",
        "5" to "English"
    )

    /**
     * Every embed url for one title.
     *
     * @param tmdbId  TMDB id of the movie or of the series
     * @param isMovie true for movies, false for series episodes
     * @param season  1-based season number (series only)
     * @param episode 1-based episode number (series only)
     */
    fun build(
        tmdbId: Int,
        isMovie: Boolean,
        season: Int? = null,
        episode: Int? = null
    ): List<Embed> {
        val type = if (isMovie) "movie" else "tv"
        val s = season ?: 1
        val e = episode ?: 1
        val tvSuffix = "/$s/$e"
        val out = ArrayList<Embed>(14)

        // VidZee — one embed per language server
        VIDZEE_SERVERS.forEach { (sr, label) ->
            val url = if (isMovie) {
                "$VIDZEE/embed/movie/$tmdbId?sr=$sr"
            } else {
                "$VIDZEE/embed/tv/$tmdbId$tvSuffix?sr=$sr"
            }
            out.add(Embed("VidZee $label", url))
        }

        // Bingr — one watch page (server list lives inside the page)
        out.add(
            Embed(
                "Bingr",
                if (isMovie) "$BINGR/watch/movie/$tmdbId" else "$BINGR/watch/$type/$tmdbId$tvSuffix"
            )
        )

        // Way2Movies — scraper api entry (server ids are probed by the extractor)
        out.add(
            Embed(
                "Way2Movies",
                if (isMovie) "$WAY2MOVIES/movie/$tmdbId" else "$WAY2MOVIES/$type/$tmdbId$tvSuffix"
            )
        )

        // Vumeto — embed page (parentOrigin is required by the player)
        val parent = java.net.URLEncoder.encode(VUMETO_PARENT, "UTF-8")
        out.add(
            Embed(
                "Vumeto",
                if (isMovie) {
                    "$VUMETO/embed/movie/$tmdbId?parentOrigin=$parent"
                } else {
                    "$VUMETO/embed/$type/$tmdbId$tvSuffix?parentOrigin=$parent"
                }
            )
        )

        // VidGold — embed page (api beside it is resolved by the extractor)
        out.add(
            Embed(
                "VidGold",
                if (isMovie) "$VIDGOLD/embed/movie/$tmdbId" else "$VIDGOLD/embed/$type/$tmdbId$tvSuffix"
            )
        )

        // Vidora — player page
        out.add(
            Embed(
                "Vidora",
                if (isMovie) "$VIDORA/movie/$tmdbId" else "$VIDORA/$type/$tmdbId$tvSuffix"
            )
        )

        // Vidbolt — embed page
        out.add(
            Embed(
                "Vidbolt",
                if (isMovie) "$VIDBOLT/movie/$tmdbId" else "$VIDBOLT/$type/$tmdbId$tvSuffix"
            )
        )

        // Vidrift — embed page
        out.add(
            Embed(
                "Vidrift",
                if (isMovie) "$VIDRIFT/embed/movie/$tmdbId" else "$VIDRIFT/embed/$type/$tmdbId$tvSuffix"
            )
        )

        return out
    }
}
