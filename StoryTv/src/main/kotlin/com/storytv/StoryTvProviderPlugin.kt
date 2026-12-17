package com.storytv

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.storytv.settings.SettingsFragment

@CloudstreamPlugin
class StoryTvProviderPlugin : Plugin() {
    override fun load(context: Context) {
        StoryTvProvider.context = context
        val sharedPref = context.getSharedPreferences("StoryTv", Context.MODE_PRIVATE)
        StorySections.sharedPref = sharedPref
        registerMainAPI(StoryTvProvider())
        openSettings = { ctx ->
            val activity = ctx as? AppCompatActivity
            activity?.let { SettingsFragment(sharedPref).show(it.supportFragmentManager, "StorySettings") }
        }
    }
}
