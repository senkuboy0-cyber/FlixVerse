// use an integer for version numbers
version = 2

cloudstream {
    language = "bn"
    description = "Fibwatch - Bangli-Kolkata Movies, Bangla Dubbed, Webseries, Hindi & Hindi-Dubbed Movies and Drama"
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
        "AsianDrama"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/Fibwatch/icon.png"
}
