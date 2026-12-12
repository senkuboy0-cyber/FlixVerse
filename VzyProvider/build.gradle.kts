// use an integer for version numbers
version = 1

android {
    namespace = "com.vzy"
}

cloudstream {
    language = "hi"
    description = "Vzy Movies and Series"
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
        "TvSeries",
        "Movie"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/VzyProvider/icon.png"
}
