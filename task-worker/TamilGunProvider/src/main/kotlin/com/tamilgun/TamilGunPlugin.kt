package com.tamilgun

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TamilGunPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TamilGunProvider())
    }
}
