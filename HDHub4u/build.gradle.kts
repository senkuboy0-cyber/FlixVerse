// use an integer for version numbers
version = 14

cloudstream {
    language = "hi"
    description = "HDHub4u Movies and Series (all qualities, TMDB artwork and description, HubCloud/HubDrive/HubCdn/Gofile/Vidaraa servers)"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/HDHub4u/icon.png"
}
