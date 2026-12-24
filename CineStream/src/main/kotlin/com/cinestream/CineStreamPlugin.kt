package com.cinestream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CineStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CineStreamProvider())
    }
}
