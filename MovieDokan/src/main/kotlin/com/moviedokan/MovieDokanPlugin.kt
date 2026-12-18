package com.moviedokan

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieDokanPlugin : Plugin() {
    override fun load(context: Context) {
        // Register the provider
        registerMainAPI(MovieDokanProvider())

        // Filepress - three mainUrl variants: subdomain wildcard, apex wildcard and a
        // robust brand handle that also matches any TLD rotation (filepress.lat/.link/filebee...)
        registerExtractorAPI(Filepress())        // https://*.filepress.*
        registerExtractorAPI(FilepressApex())    // https://filepress.*
        registerExtractorAPI(FilepressHandle())  // filepress.*
    }
}
