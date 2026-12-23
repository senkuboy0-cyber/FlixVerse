package com.hdmovie2

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HDMovie2Plugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(HDMovie2Provider())

        // Stream player extractors:
        // hdm2-player (newhdmovie2.cz/hdm2-player/<slug>) JWPlayer handshake
        // AbyssPlayer (player.abyssplayer.com/<slug>) sealed mp4 sources
        registerExtractorAPI(Hdm2PlayerExtractor())
        registerExtractorAPI(AbyssPlayerExtractor())
    }
}
