package com.raava

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.raava.registerTacitExtractors
import android.content.Context

@CloudstreamPlugin
class SoloLatinoProviderPlugin: Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SoloLatinoProvider())
        registerTacitExtractors()
    }
}