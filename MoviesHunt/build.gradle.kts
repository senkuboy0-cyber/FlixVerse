// use an integer for version numbers
version = 5

cloudstream {
    language = "hi"
    description = "MoviesHunt Movies and Series (all qualities, watch online, TMDB artwork + episode info)"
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
        "TvSeries"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/MoviesHunt/icon.png"
}
