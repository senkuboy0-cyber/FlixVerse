// use an integer for version numbers
version = 11

cloudstream {
    language = "bn"
    description = "MovieDokan Provider for Movies and TV Series (DL Dokan multi-server streams and downloads)"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/MovieDokan/icon.png"
}
