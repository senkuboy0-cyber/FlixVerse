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
        registerExtractorAPI(HubCloud())    // hubcloud.* drive + box pages
        registerExtractorAPI(HubDrive())    // hubdrive.* file pages
        registerExtractorAPI(HubCdn())      // hubcdn.* file pages
        registerExtractorAPI(GoFile())      // gofile.io (HubCloud box button)
        registerExtractorAPI(Vidaraa())     // vidaraa.cc + ogbnequ.store backup
        registerExtractorAPI(StreamTape())  // streamtape.* watch links
        registerExtractorAPI(HdStream4u())  // hdstream4u.com watch iframes
        registerExtractorAPI(TurboVid())    // hubstream.art player-2 links
        registerExtractorAPI(WatchHd())     // watchhd.upns.live player links
        registerExtractorAPI(TurboEmbed())  // turboembed.com direct urls (TurboVid backup)

        // mirror platform pages reached through hblinks archives and watch
        // buttons of newer posts
        registerExtractorAPI(Multicloudlinks()) // multicloudlinks.* view + watch pages
        registerExtractorAPI(Gdbazar())     // gdbazar.* watch player streams
        registerExtractorAPI(Gdflix())      // gdflix.* file pages
        registerExtractorAPI(Filepress())   // filepress.* SPA files
        registerExtractorAPI(FileBee())     // filebee.* (same platform)
        registerExtractorAPI(AdvTape())      // advtpe.com watch / player-2 (tape family)
        registerExtractorAPI(StreamWire())   // streamwire.net watch links (tape family)
        registerExtractorAPI(ShaveTape())    // shavetape.cash watch links (tape family)
        registerExtractorAPI(Linkrit())      // linkrit.com/view direct mirrors
        registerExtractorAPI(Linkscare())    // linkscare.net/view direct mirrors
        // 4khdhub.* pages are Resolver4K's own territory (provider routes
        // them directly); no extractor registration to avoid double handling

        // PA player family. play4u is registered first so the hdplay4u
        // prefix check wins for its own domain (reverse iteration order).
        registerExtractorAPI(Play4u())      // play4u.org watch pages
        registerExtractorAPI(HdPlay())      // hdplay4u.tv watch pages
        registerExtractorAPI(HdPlayNet())   // hdplay4u.net watch pages (live domain)
        registerExtractorAPI(PlayDrive())   // playdrive.vip watch pages
    }
}
