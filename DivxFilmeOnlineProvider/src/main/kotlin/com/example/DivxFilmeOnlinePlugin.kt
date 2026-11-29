package com.example // schimbă cu pachetul tău

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class DivxFilmeOnlinePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DivxFilmeOnlineProvider())
    }
}
