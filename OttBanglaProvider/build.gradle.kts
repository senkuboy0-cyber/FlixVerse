// use an integer for version numbers
version = 4

android {
    // Root build sets namespace "com.anime"; override so resources are looked up under com.ottbangla
    namespace = "com.ottbangla"
}

cloudstream {
    language = "bn"
    description = "OttBangla Movies and Series"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/OttBanglaProvider/icon.png"
}
