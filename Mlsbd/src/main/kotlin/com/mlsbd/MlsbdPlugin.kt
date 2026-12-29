package com.mlsbd

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class MlsbdPlugin : Plugin() {
    override fun load(context: Context) {
        // Register the provider
        registerMainAPI(MlsbdProvider())

        // Filepress - one bare brand handle covers every subdomain and TLD rotation
        registerExtractorAPI(Filepress())

        // Multicloudlinks - same three mainUrl variants
        registerExtractorAPI(Multicloudlinks())        // https://*.multicloudlinks.*
        registerExtractorAPI(MulticloudlinksApex())    // https://multicloudlinks.*
        registerExtractorAPI(MulticloudlinksHandle())  // multicloudlinks.*

        // Gdflix - one bare brand handle covers every subdomain and TLD rotation
        registerExtractorAPI(Gdflix())

        // Gdxfiles - same three mainUrl variants
        registerExtractorAPI(Gdxfiles())        // https://*.gdxfiles.*
        registerExtractorAPI(GdxfilesApex())    // https://gdxfiles.*
        registerExtractorAPI(GdxfilesHandle())  // gdxfiles.*

        // generic file-host mirrors still reachable from the site
        registerExtractorAPI(HubCloud())
    }
}
