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
        registerExtractorAPI(Vidrift())        // embed.vidrift.net embeds (bigbang + provider cascade)
        registerExtractorAPI(Vidbolt())       // vidbolt.xyz / vidbolt.st embeds
        registerExtractorAPI(VidOut())        // vidout.pages.dev embeds (github playlist backend)
        registerExtractorAPI(CineVerse())     // rozgarlelo.modiplay.xyz server hub
        registerExtractorAPI(CineVerseAlt())  // cineverse.modiplay.xyz server hub (backup host)
        registerExtractorAPI(Neozen())       // streams.theneozen.com embeds (mirror gate)
        registerExtractorAPI(HubPlay())       // hdplay4u.net sealed watch pages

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
    }
}
