package com.example.filmebro

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FilmeBroPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(FilmeBroProvider())
    }
}
