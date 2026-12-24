// use an integer for version numbers
version = 1

cloudstream {
    language = "hi"
    description = "FlixHub movies, series and K-dramas (flixhub.us catalog, multi-server streams)"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/FlixHub/icon.png"
}
