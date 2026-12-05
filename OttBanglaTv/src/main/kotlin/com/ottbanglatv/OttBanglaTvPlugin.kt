package com.ottbanglatv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OttBanglaTvPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(OttBanglaTvProvider())
    }
}
