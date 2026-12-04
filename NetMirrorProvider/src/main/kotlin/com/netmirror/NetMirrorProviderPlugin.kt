package com.netmirror

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.netmirror.settings.SettingsFragment

@CloudstreamPlugin
class NetMirrorProviderPlugin : Plugin() {
    override fun load(context: Context) {
        val sharedPref = context.getSharedPreferences("NetMirror", Context.MODE_PRIVATE)
        AoneroomApi.sharedPref = sharedPref
        NetMirrorSections.sharedPref = sharedPref
        registerMainAPI(NetMirrorProvider())
        openSettings = { ctx ->
            val activity = ctx as? AppCompatActivity
            activity?.let { SettingsFragment(sharedPref).show(it.supportFragmentManager, "NetMirrorSettings") }
        }
    }
}
