package com.example.subsro

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class SubsRoPlugin : Plugin() {
    override fun load(context: Context) {
        registerSubtitlesApi(SubsRoProvider(context))
    }
}
