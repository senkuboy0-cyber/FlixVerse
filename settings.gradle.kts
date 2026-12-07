plugins {
    // Let Gradle download a JDK 17 toolchain when the machine only has another
    // JDK (the sandbox has 21); CI already has 17 and is unaffected.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "FlixVerse"
include("MlsbdProvider")
include("CastleTvProvider")
include("MovieBoxProvider")
include("FourKHDHubProvider")
include("NetMirrorProvider")
include("OttBanglaProvider")
include("StoryTvProvider")
include("RocketReelsProvider")
