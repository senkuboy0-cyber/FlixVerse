// use an integer for version numbers
version = 3

cloudstream {
    language = "hi"
    description = "VegaMovieZ Movies and Series (all qualities, TMDB artwork + episode info)"
    authors = listOf("senkuboy0-cyber")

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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/VegaMovieZ/icon.png"
}
