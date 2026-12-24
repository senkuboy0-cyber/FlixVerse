package com.flixhub

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FlixHubPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(FlixHubProvider())
        // iframe extractors used by the VersePlay server buttons
        registerExtractorAPI(VSharedPlayer())
        registerExtractorAPI(FileSunny())
        registerExtractorAPI(TodayFiles())
        registerExtractorAPI(StreamHG())
        registerExtractorAPI(Vidara())
        registerExtractorAPI(HDPlay4U())
    }
}
