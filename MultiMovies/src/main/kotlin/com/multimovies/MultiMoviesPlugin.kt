package com.multimovies

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MultiMoviesPlugin : Plugin() {
    override fun load(context: Context) {
        // Provider
        registerMainAPI(MultiMoviesProvider())

        // Watch page servers (the server buttons of every watch page)
        registerExtractorAPI(Vidrift())        // embed.vidrift.net embeds (bigbang + full provider cascade)
        registerExtractorAPI(Vidbolt())       // vidbolt.xyz / vidbolt.st embeds (every server via only=)
        registerExtractorAPI(VidOut())        // vidout.pages.dev embeds (github playlist backend)
        registerExtractorAPI(CineVerse())     // rozgarlelo.modiplay.xyz server hub
        registerExtractorAPI(CineVerseAlt())  // cineverse.modiplay.xyz server hub (backup host)
        registerExtractorAPI(Neozen())       // streams.theneozen.com embeds (mirror gate + fallbacks)
        registerExtractorAPI(HubPlay())       // hdplay4u.net sealed watch pages
        registerExtractorAPI(HubPlayTv())     // hdplay4u.tv mirror of the same player

        // Embed hosts behind those server pages
        registerExtractorAPI(VidSharedBase()) // vsembed.com
        registerExtractorAPI(FileSunny())     // filesunny-play.com
        registerExtractorAPI(TodayFiles())    // todayfiles-play.com
        registerExtractorAPI(Vidara())        // vidara.to
        registerExtractorAPI(ByseBase())      // bysetayico.com
        registerExtractorAPI(ByseMirror())    // bysebuho.com
        registerExtractorAPI(PackedPlayer())  // morencius.com
        registerExtractorAPI(StreamHG())     // multimoviesshg.com
        registerExtractorAPI(Hanerix())      // hanerix.com
        registerExtractorAPI(StreamHgCom())  // streamhg.com mirror
        registerExtractorAPI(Vibuxer())      // vibuxer.com (packed jwplayer family)

        // Hosts the crawls found on top of the watch pages
        registerExtractorAPI(StreamTapeSite()) // streamtape.site /e/ pages (robotlink chain)
        registerExtractorAPI(Abyss())        // play.abyssplayer.com (enc-dec.app decode)

        // Fallback embeds of the GD mirror page
        registerExtractorAPI(VidRock())       // vidrock.net (AES-GCM sealed api urls)
        registerExtractorAPI(VidNest())       // vidnest.fun (same vidrock platform)
        registerExtractorAPI(InsertUnit())    // api.insertunit.ws (inline dash/hls source)
        registerExtractorAPI(Vidfast())      // vidfast.vc (VFM3 -> WebView intercept + subs)
        registerExtractorAPI(Vidup())        // vidup.to (same vidfast platform)
        registerExtractorAPI(CineSrc())      // cinesrc.st (challenge -> WebView intercept)
        registerExtractorAPI(Vidlink())      // vidlink.pro (wasm+sodium -> WebView intercept)
        registerExtractorAPI(Ythd())         // ythd.org (stellar wasm -> WebView intercept)
        registerExtractorAPI(Vidly())        // vidly.pro (sealed api + WebView fallback)
        registerExtractorAPI(Filmu())        // embed.filmu.in (redirects to vidly.pro)
        registerExtractorAPI(VsEmbedRu())  // vsembed.ru (CF-gated -> WebView intercept)

        // mixdrop.ag and voe.sx are covered by the app's built-in extractors
    }
}
