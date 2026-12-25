// use an integer for version numbers
version = 1

cloudstream {
    language = "hi"
    description = "ZXCStream movies and series (TMDB catalog, 6 backup servers)"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/ZXCStream/icon.png"
}
