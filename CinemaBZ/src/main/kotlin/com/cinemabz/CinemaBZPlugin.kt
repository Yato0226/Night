package com.cinemabz

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CinemaBZPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CinemaBZ())
    }
}
