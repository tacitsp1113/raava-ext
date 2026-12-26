package com.raava

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context
import com.lagradost.cloudstream3.movieproviders.LaMovieProvider
import com.raava.registerTacitExtractors

@CloudstreamPlugin
class LaMovieProviderPlugin: Plugin() {
    override fun load(context: Context) {
        registerMainAPI(LaMovieProvider())
        registerTacitExtractors()
    }
}
