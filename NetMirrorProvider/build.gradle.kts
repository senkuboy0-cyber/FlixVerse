// use an integer for version numbers
version = 1

android {
    // Root build sets namespace "com.anime"; override so resources resolve under com.netmirror
    namespace = "com.netmirror"
}

dependencies {
    val implementation by configurations
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.14.0")
}

cloudstream {
    language = "hi"
    description = "NetMirror Movies and Series (multi-audio)"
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

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/NetMirrorProvider/icon.png"
}
