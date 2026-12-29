package com.hitv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HiTVPlugin : Plugin() {
    override fun load(context: Context) {
        appContext = context
        registerMainAPI(HiTVProvider())
    }

    companion object {
        /** Needed to open the hidden WebView that passes Cloudflare. */
        @Volatile
        var appContext: Context? = null
    }
}
