package com.movieshunt

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MoviesHuntPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(MoviesHuntProvider())

        // Download host extractors. One open base class per family: its
        // mainUrl prefix routes every domain of that family through
        // loadExtractor.
        registerExtractorAPI(HubCloud())       // hubcloud.* drive / box / video pages
        registerExtractorAPI(DgDrive())         // dgdrive.pro (hubcloud family front)
        registerExtractorAPI(VCloud())         // vcloud.my (hubcloud family front)
        registerExtractorAPI(HubDrive())       // hubdrive.* file pages (instant download)
        registerExtractorAPI(Gdflix())         // gdflix.* file pages (cflare/cloud flow)
        registerExtractorAPI(GdLink())         // gdlink.dev (same file page engine)
        registerExtractorAPI(DriveBot())       // drivebot.* mirrors
        registerExtractorAPI(GoFile())         // gofile.io (hubcloud box button)
        registerExtractorAPI(FilepressBase())  // filepress.* SPA file pages
        registerExtractorAPI(FileBeeBase())    // filebee.* (same SPA platform)
        registerExtractorAPI(Fastxyz())        // fastxyz.in (MediaFire front)

        // Watch-online player of the site's embeds
        registerExtractorAPI(PlayDrive())      // playdrive.vip watch pages
        registerExtractorAPI(Play4u())        // play4u.org (same player family)
    }
}
