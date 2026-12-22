package com.hdplay4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HDPlay4uPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HDPlay4uProvider())
    }
}
