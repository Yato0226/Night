package com.animepahe

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimePahePlugin : Plugin() {
    var activity: AppCompatActivity? = null

    override fun load(context: Context) {
        activity = context as? AppCompatActivity
        val prefs = context.getSharedPreferences("animepahe_cf", Context.MODE_PRIVATE)
        val provider = AnimePahe(context, prefs)
        provider.plugin = this
        registerMainAPI(provider)
    }
}