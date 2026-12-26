package com.raava

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PoseidonHDProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PoseidonHDProvider())
        registerTacitExtractors()
    }
}
