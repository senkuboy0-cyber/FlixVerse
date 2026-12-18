version = 1

cloudstream {
    language = "bn"
    authors = listOf("senkuboy0-cyber")
    description = "MovieLinkBD provider for movies, series, drama and anime - per-episode streams, direct downloads and subtitles"
    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1
    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/MovieLinkBD/icon.png"
}
