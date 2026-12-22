package com.pvrplay

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PvrPlayPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PvrPlayProvider())
    }
}
