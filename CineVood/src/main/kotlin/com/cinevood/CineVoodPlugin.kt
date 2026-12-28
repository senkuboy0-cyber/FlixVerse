package com.cinevood

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CineVoodPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(CineVoodProvider())

        // Download host extractors
        registerExtractorAPI(HubCloud())       // hubcloud.* drive + box pages (FSL/T3/Buzz/MGT/Pixel/GDrive servers)
        registerExtractorAPI(Gdflix())         // gdflix.* file pages (cflare/cloud flow)
        registerExtractorAPI(Filepress())       // filepress.* SPA (watch + download APIs)
        registerExtractorAPI(OxxFile())         // oxxfile.info packs and single files
        registerExtractorAPI(DriveHub())        // drivehub.* file pages (secure mirror flow)
        registerExtractorAPI(VikingFile())      // vikingfile.com (turnstile protected)

        // Watch-online iframe hosts
        registerExtractorAPI(Vidara())         // vidara.to / vidaraa.cc watch pages (jwplayer m3u8)
        registerExtractorAPI(StrmUp())         // strmup.to watch pages
        registerExtractorAPI(Vinovo())         // vinovo.to download/watch pages

        // DoodStream family (dood.to / d000d.com / dooood.com / ds2play.com)
        registerExtractorAPI(Dood())
        registerExtractorAPI(D000d())
        registerExtractorAPI(Dooood())
        registerExtractorAPI(Ds2Play())

        // StreamWish family (streamwish.com / embedwish.com / wishonly.site / awish.* / vidwish.com)
        registerExtractorAPI(StreamWish())
        registerExtractorAPI(EmbedWish())
        registerExtractorAPI(WishOnly())
        registerExtractorAPI(Awish())
        registerExtractorAPI(VidWish())
    }
}
