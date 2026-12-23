package com.hdhub4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HDHub4uPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(HDHub4uProvider())

        // Download host extractors (MovieDokan style: one open base class per
        // family, its mainUrl prefix routes every domain of the family)
        registerExtractorAPI(HubCloudExtractor())   // hubcloud.* drive + box pages
        registerExtractorAPI(HubDriveExtractor())   // hubdrive.* file pages
        registerExtractorAPI(HubCdnExtractor())     // hubcdn.* file pages
        registerExtractorAPI(GoFileExtractor())     // gofile.io (HubCloud box button)
        registerExtractorAPI(VidaraaExtractor())    // vidaraa.cc + ogbnequ.store backup
        registerExtractorAPI(HdPlayExtractor())     // hdplay4u.tv watch pages (Seal)
        registerExtractorAPI(PlayDriveExtractor())  // playdrive.vip watch pages (Seal)
    }
}
