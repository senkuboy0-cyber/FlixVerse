version = 2

dependencies {
    val implementation by configurations
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.14.0")
}

cloudstream {
    language = "hi"
    authors = listOf("senkuboy0-cyber")
    description = "Story TV short dramas and vertical series provider"
    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "TvSeries"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/StoryTvProvider/icon.png"
}
