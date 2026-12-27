package com.movies4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Movies4uPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(Movies4uProvider())

        // Download host extractors. One open base class per family: its
        // mainUrl prefix routes every domain of that family through
        // loadExtractor.
        registerExtractorAPI(HubCloud())       // hubcloud.* drive + box pages
        registerExtractorAPI(VCloud())         // vcloud.my (old hubcloud front)
        registerExtractorAPI(Gdflix())         // gdflix.* file pages (cflare/cloud flow)
        registerExtractorAPI(DriveBot())       // drivebot.* mirrors (GDFlix drivebot button)
        registerExtractorAPI(GoFile())         // gofile.io (HubCloud box button)

        // Watch-online iframe (PA player family, seal-protected stream)
        registerExtractorAPI(PlayDrive())      // playdrive.vip watch pages
    }
}
