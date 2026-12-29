// use an integer for version numbers
version = 2

cloudstream {
    language = "hi"
    description = "AniVortex — Anime, Movies & TV Series streaming (all languages, subtitles)"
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
        "Anime",
        "AnimeMovie"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/AniVortex/icon.png"
}
