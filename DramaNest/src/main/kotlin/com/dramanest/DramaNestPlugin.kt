package com.dramanest

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DramaNestPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(DramaNestProvider())

        // Embed player extractors. Each one resolves the video and subtitle
        // urls of every server its player exposes.
        registerExtractorAPI(VidZee())        // player.vidzee.wtf language servers
        registerExtractorAPI(Bingr())         // bingr.st watch pages
        registerExtractorAPI(Way2Movies())    // scraper.way2movies.fun direct files
        registerExtractorAPI(Vumeto())        // player.vumeto.live resolve api
        registerExtractorAPI(VidGold())       // player.vidgold.net lane api
        registerExtractorAPI(Vidora())        // vidora.ac content edge + prism lane
        registerExtractorAPI(Vidbolt())       // vidbolt.st per-server resolve api
        registerExtractorAPI(Vidrift())       // embed.vidrift.net provider cascade
    }
}
