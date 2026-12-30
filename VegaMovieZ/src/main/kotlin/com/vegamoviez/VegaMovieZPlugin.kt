package com.vegamoviez

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VegaMovieZPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(VegaMovieZProvider())

        // Download host extractors. One open base class per family: its
        // mainUrl prefix routes every domain of that family through
        // loadExtractor.
        registerExtractorAPI(HubCloud())       // hubcloud.* drive + box pages
        registerExtractorAPI(VCloud())         // vcloud.my (old hubcloud front)
        registerExtractorAPI(HubDrive())       // hubdrive.* file pages (instant download)
        registerExtractorAPI(Gdflix())         // gdflix.* file pages (cflare/cloud flow)
        registerExtractorAPI(GdLink())         // gdlink.dev (same file page engine)
        registerExtractorAPI(DriveBot())       // drivebot.* mirrors (gdrive fronts)
        registerExtractorAPI(GoFile())         // gofile.io (hubcloud box button)
        registerExtractorAPI(Filepress())      // filepress.* (Filepress SPA platform)
        registerExtractorAPI(Filebee())        // filebee.* (same SPA platform)
        registerExtractorAPI(Fastxyz())        // fastxyz.in (MediaFire front)
        registerExtractorAPI(FastDl())         // fastdl.beer (gdrive instant fronts)

        // Watch-online players
        registerExtractorAPI(VegaPlay())       // vegaplay.im watch pages (sealed stream)
        registerExtractorAPI(PlayDrive())      // playdrive.vip watch pages (same family)
        registerExtractorAPI(Play4u())         // play4u.org (same family)
        registerExtractorAPI(M4uPlay())        // m4uplay.quest watch pages (jwplayer)
    }
}
