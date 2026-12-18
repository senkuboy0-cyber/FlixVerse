package com.movielinkbd

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieLinkBDPlugin : Plugin() {
    override fun load(context: Context) {
        // All streams (HLS + mirror + MP4 + downloads) are emitted directly by
        // the provider, so no extra extractor APIs are needed here.
        registerMainAPI(MovieLinkBD())
    }
}
