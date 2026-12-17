package com.ottbangla

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OttBanglaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(OttBanglaProvider())
    }
}
