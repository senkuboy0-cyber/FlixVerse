package com.hindidrama

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HindiDramaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HindiDramaProvider())
        // extractors are routed through HindiDramaExtractors.route(); they are
        // still registered so CloudStream can call them directly when a raw
        // player url (e.g. from a result page) shows up.
        registerExtractorAPI(Abyss())
        registerExtractorAPI(LuluStream())
        registerExtractorAPI(Earnvids())
        registerExtractorAPI(Vidara())
        registerExtractorAPI(Vidmoly())
        registerExtractorAPI(StreamTape())
        registerExtractorAPI(Upbolt())
        registerExtractorAPI(Byse())
        registerExtractorAPI(Vidrift())
        registerExtractorAPI(Vidly())
    }
}
