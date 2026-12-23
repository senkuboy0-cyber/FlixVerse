package com.hdhub4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HDHub4uPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(HDHub4uProvider())

        // Download host extractors. One open base class per family: its
        // mainUrl prefix routes every domain of that family through
        // loadExtractor.
        registerExtractorAPI(HubCloudExtractor())    // hubcloud.* drive + box pages
        registerExtractorAPI(HubDriveExtractor())    // hubdrive.* file pages
        registerExtractorAPI(HubCdnExtractor())      // hubcdn.* file pages
        registerExtractorAPI(GoFileExtractor())      // gofile.io (HubCloud box button)
        registerExtractorAPI(VidaraaExtractor())     // vidaraa.cc + ogbnequ.store backup
        registerExtractorAPI(StreamTapeExtractor())  // streamtape.* watch links
        registerExtractorAPI(HdStream4uExtractor())  // hdstream4u.com watch iframes
        registerExtractorAPI(TurboVidExtractor())    // hubstream.art player-2 links
        registerExtractorAPI(WatchHdExtractor())     // watchhd.upns.live player links

        // PA player family. play4u is registered first so the hdplay4u.tv
        // prefix check wins for its own domain (reverse iteration order).
        registerExtractorAPI(Play4uExtractor())      // play4u.org watch pages
        registerExtractorAPI(HdPlayExtractor())      // hdplay4u.tv watch pages
        registerExtractorAPI(PlayDriveExtractor())   // playdrive.vip watch pages
    }
}
