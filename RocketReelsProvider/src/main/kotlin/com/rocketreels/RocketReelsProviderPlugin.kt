package com.rocketreels

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class RocketReelsProviderPlugin : Plugin() {
    override fun load(context: Context) {
        RocketReelsProvider.context = context
        registerMainAPI(RocketReelsProvider())
    }
}
