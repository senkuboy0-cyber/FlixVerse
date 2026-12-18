package com.moviedokan

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieDokanPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(MovieDokanProvider())

        // Download host extractors - each also registers a wildcard variant so
        // domain rotations still route through loadExtractor
        registerExtractorAPI(Filepress())         // https://*.filepress.*
        registerExtractorAPI(FilepressApex())     // https://filepress.*
        registerExtractorAPI(FilepressHandle())   // filepress.*
        registerExtractorAPI(FileBee())           // filebee.*
        registerExtractorAPI(BuzzHeavier())       // buzzheavier.com
        registerExtractorAPI(BuzzHeavierMirror()) // buzzheavier.*
        registerExtractorAPI(VikingFile())        // vikingfile.com
        registerExtractorAPI(VikingFileMirror())  // vikingfile.*
        registerExtractorAPI(VikingFileAlt())     // vik1ngf1le.*
        registerExtractorAPI(GoFile())            // gofile.io
        // single XCloud registration: mainUrl "xcloud" routes every
        // xcloud* domain (xcloud1.space, xcloud1.sbs, xcloud.asia and the
        // new1-4/stream/cdn/www subdomains, plus future rotations) through
        // one extractor — no per-domain classes needed
        registerExtractorAPI(XCloud())            // xcloud*
    }
}
