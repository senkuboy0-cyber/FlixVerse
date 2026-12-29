package com.anivortex

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AniVortexPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniVortexProvider())
    }
}
