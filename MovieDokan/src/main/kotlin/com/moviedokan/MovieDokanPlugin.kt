package com.moviedokan

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieDokanPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(MovieDokanProvider())

        // Download host extractors - one open base class per family carries
        // all the logic; its mainUrl prefix routes every domain of the family
        // through loadExtractor (startsWith match, fuzzy>80 for subdomains),
        // so no per-domain wrapper classes are registered
        registerExtractorAPI(FilepressBase())     // filepress.* (all TLDs + subdomains)
        registerExtractorAPI(FileBeeBase())       // filebee.*
        registerExtractorAPI(BuzzHeavierBase())   // buzzheavier.*
        registerExtractorAPI(VikingFileBase())    // vikingfile.*
        registerExtractorAPI(GoFileBase())        // gofile.io
        registerExtractorAPI(GdflixBase())        // gdflix.* (old fastdokan tickets hand out gdlink.dev 302s)
        registerExtractorAPI(XCloudBase())        // xcloud* — every XCloud domain
    }
}
