package com.hydrahd

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HydraHDPlugin : Plugin() {
    override fun load(context: android.content.Context) {
        val provider = HydraHD(context)
        provider.plugin = this
        registerMainAPI(provider)
    }
}
