package com.lk21

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class LK21Plugin : BasePlugin() {
    override fun load() {
        registerMainAPI(LK21())
    }
}
