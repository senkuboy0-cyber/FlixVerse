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
        registerExtractorAPI(HubDrive())       // hubdrive.* file pages (instant download)
        registerExtractorAPI(VCloud())         // vcloud.my (old hubcloud front)
        registerExtractorAPI(Gdflix())         // gdflix.* file pages (cflare/cloud flow)
        registerExtractorAPI(GdLink())         // gdlink.dev (same GDFlix engine)
        registerExtractorAPI(DriveBot())       // drivebot.* mirrors (GDFlix drivebot button)
        registerExtractorAPI(GoFile())         // gofile.io (HubCloud box button)
        registerExtractorAPI(Filepress())      // filepress.* (Filepress SPA platform)
        registerExtractorAPI(Filebee())        // filebee.* (same SPA platform)
        registerExtractorAPI(Fastxyz())        // fastxyz.in (MediaFire front)

        // Watch-online iframe (PA player family, seal-protected stream) and
        // the newer jwplayer watch host
        registerExtractorAPI(PlayDrive())      // playdrive.vip watch pages
        registerExtractorAPI(Play4u())         // play4u.org (same PA player family)
        registerExtractorAPI(M4uPlay())        // m4uplay.quest watch pages (VidHide-style player)
    }
}
