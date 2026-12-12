package com.vzy

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VzyPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VzyProvider())
    }
}
