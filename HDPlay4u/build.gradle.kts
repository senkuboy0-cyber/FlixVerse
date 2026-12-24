// use an integer for version numbers
version = 3

cloudstream {
    language = "hi"
    description = "HDPlay4u Movies and Series with multi audio (Hindi, Tamil, Telugu, English and more), TMDB artwork"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/HDPlay4u/icon.png"
}
