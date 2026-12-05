// use an integer for version numbers
version = 1

android {
    // Root build sets namespace "com.anime"; override so resources are looked up under com.screenix
    namespace = "com.screenix"
}

cloudstream {
    language = "bn"
    description = "Screenix Movies and Series"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/ScreenixProvider/icon.png"
}
