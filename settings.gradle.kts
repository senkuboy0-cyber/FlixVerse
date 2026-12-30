plugins {
    // Let Gradle download a JDK 17 toolchain when the machine only has another
    // JDK (the sandbox has 21); CI already has 17 and is unaffected.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "FlixVerse"
include("Mlsbd")
include("CastleTv")
include("MovieBox")
include("FourKHDHub")
include("OttBangla")
include("MovieLinkBD")
include("MovieDokan")
include("Einthusan")
include("HDPlay4u")
include("PvrPlay")
include("HDHub4u")
include("CineStream")
include("HindiDrama")
include("Fibwatch")
include("Movies4u")
include("CineVood")
include("MoviesDrive")
include("MultiMovies")
include("MoviesHunt")
include("AniVortex")
include("VegaMovieZ")
