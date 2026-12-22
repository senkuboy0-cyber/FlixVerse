// use an integer for version numbers
version = 7

cloudstream {
    language = "hi"
    description = "PvrPlay movies and web series with multi audio servers (Hindi, Bengali, Tamil, Telugu, English and more), subtitles and TMDB artwork"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/PvrPlay/icon.png"
}
