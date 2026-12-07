version = 1

cloudstream {
    language = "hi"
    authors = listOf("senkuboy0-cyber")
    description = "Rocket Reels vertical dramas and short movies provider"
    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "Movie",
        "TvSeries"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/RocketReelsProvider/icon.png"
}
