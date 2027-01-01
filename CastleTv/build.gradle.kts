import com.lagradost.cloudstream3.gradle.tasks.CompileDexTask

// use an integer for version numbers
version = 54

// The CloudStream gradle plugin packs a module into ONE classes.dex assembled from
// this module's own sources only: src/main/java and every jar/AAR dependency are
// ignored by its compileDex task, so a normal runtime dependency is simply missing
// when the app loads the plugin. Only two things work:
//   * compileOnly - classes the CloudStream host app already ships; they resolve
//     from the host classloader at runtime (appcompat below, the brotli API below).
//   * vendored sources - compiled into the dex by this build, like the Brotli
//     decoder under src/main/brotli wired in by the compileBrotli task below.
// See src/main/brotli/org/brotli/dec/LICENSE (MIT).

val brotliClassesDir = layout.buildDirectory.dir("brotli-classes")
val compileBrotli = tasks.register<JavaCompile>("compileBrotli") {
    group = "build"
    description = "Compiles the vendored org.brotli.dec sources for the plugin dex"
    source(fileTree("src/main/brotli"))
    classpath = files()
    destinationDirectory.set(brotliClassesDir)
    // release instead of a pinned toolchain: any JDK >= 11 compiles the same
    // classfile, so no JDK 17 download is ever needed for this task
    options.release.set(11)
}

// Append the Brotli classes to whatever the compileDex task dexes
tasks.matching { it.name == "compileDex" }.configureEach {
    dependsOn(compileBrotli)
    (this as CompileDexTask).input.from(brotliClassesDir)
}

android {
    // Root build sets namespace "com.anime"; override so BuildConfig is generated in com.castletv
    namespace = "com.castletv"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        // In the original repo this field was injected from the root build.gradle.kts
        buildConfigField("String", "CASTLE_SUFFIX", "\"T!BgJB\"")
    }
}

dependencies {
    val compileOnly by configurations
    // Provided by the CloudStream host app at runtime; needed on the compile
    // classpath for the settings dialog.
    compileOnly("androidx.appcompat:appcompat:1.7.1")
    // The brotli classes that ship inside the plugin come from src/main/brotli;
    // this only puts the decoder API on the compile classpath.
    compileOnly("org.brotli:dec:0.1.2")
}

cloudstream {
    language = "hi"
    // All of these properties are optional, you can safely remove them

    description = "Castle TV Movies and Series Provider"
    authors = listOf("senkuboy0-cyber")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "Movie",
        "TvSeries"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixVerse/refs/heads/main/CastleTv/icon.png"
}
