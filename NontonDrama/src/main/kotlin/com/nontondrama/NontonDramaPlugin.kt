package com.nontondrama

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class NontonDramaPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(NontonDrama())
    }
}
