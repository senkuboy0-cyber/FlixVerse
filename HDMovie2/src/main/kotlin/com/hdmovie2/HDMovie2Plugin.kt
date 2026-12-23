package com.hdmovie2

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HDMovie2Plugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(HDMovie2Provider())

        // Stream player extractors (hosts found by the /movie/ pages 1..639 scan):
        // Ultra Stream V3 - the JWPlayer handshake family
        registerExtractorAPI(Hdm2PlayerExtractor())      // newhdmovie2.cz/hdm2-player/<slug>
        registerExtractorAPI(Hdm2PlayerAltExtractor())   // hdmovie2a.biz/hdm2-player/<slug>
        registerExtractorAPI(Hdm2BizExtractor())         // hdm2.biz/play?v=<slug>
        // Ultra Stream 2 - the AbyssPlayer (IAMCDN) family
        registerExtractorAPI(PrvsPlayerExtractor())      // prvs.top/?v=<slug>
        registerExtractorAPI(AbyssPlayerExtractor())     // cxhxx.com/?v=<slug>
        registerExtractorAPI(AbyssDirectExtractor())     // player.abyssplayer.com/<slug>
        registerExtractorAPI(AbyssBareExtractor())       // abyssplayer.com/<slug>
        // Deprecated V2 + gate hosts (registered so loadExtractor never
        // falls through silently, which used to hang the app spinner)
        registerExtractorAPI(MolopExtractor())           // molop.art/watch?v=<slug>
        registerExtractorAPI(ItServiceExtractor())       // it-service.lat/e/<slug>
        registerExtractorAPI(CastHqExtractor())          // casthq.to/e/<slug>
    }
}
