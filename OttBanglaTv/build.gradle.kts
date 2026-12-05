// use an integer for version numbers
version = 2

android {
    // Root build sets namespace "com.anime"; override so resources are looked up under com.ottbanglatv
    namespace = "com.ottbanglatv"
}

cloudstream {
    language = "bn"
    description = "OttBangla Live TV Channels"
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
        "Live"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/OttBanglaTv/icon.png"
}
