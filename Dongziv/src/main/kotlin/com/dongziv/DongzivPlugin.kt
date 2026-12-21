package com.dongziv

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class DongzivPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(Dongziv())
    }
}
