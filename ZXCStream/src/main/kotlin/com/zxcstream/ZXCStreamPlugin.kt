package com.zxcstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ZXCStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ZXCStreamProvider())
    }
}
