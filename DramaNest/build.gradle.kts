// use an integer for version numbers
version = 1

cloudstream {
    language = "ko"
    description = "K-Drama & C-Drama movies and series (fully TMDB based, multi-language embed servers)"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/DramaNest/icon.png"
}
