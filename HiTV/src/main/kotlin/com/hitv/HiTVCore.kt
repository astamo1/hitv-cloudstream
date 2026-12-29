package com.hitv

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlin.coroutines.resume

/**
 * HiTV core helpers.
 *
 * hitvweb.org answers plain HTTP clients with the Cloudflare "Just a moment..."
 * page. The app's own browser can pass that check, so every page is read the
 * same way FaselHDX (cartoonyrepo) does it:
 *
 *  1. A cheap plain request first. It works when the device already holds a
 *     clearance cookie, and it is fast.
 *  2. When the plain request returns the challenge page, the URL is opened in
 *     one hidden WebView. The challenge passes by itself, and the finished
 *     page HTML is read back with JavaScript.
 *
 * The same WebView keeps the clearance cookie, so later pages and the player
 * hosts get the cookies they expect.
 */

internal const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

internal const val SITE_HOST = "hitvweb.org"

/** True when the HTML is Cloudflare's challenge page and not a real page. */
internal fun isChallengeHtml(html: String?): Boolean {
    if (html.isNullOrBlank()) return true
    val head = html.take(4000)
    return head.contains("Just a moment", ignoreCase = true) ||
        head.contains("cf-challenge", ignoreCase = true) ||
        head.contains("challenge-platform", ignoreCase = true) ||
        head.contains("Attention Required", ignoreCase = true) ||
        head.contains("Checking your browser", ignoreCase = true)
}

internal fun cookiesFor(url: String): String? = try {
    CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
} catch (_: Throwable) {
    null
}

/** Browser-like headers. The site cookie is added only for the site itself. */
internal fun siteHeaders(url: String, referer: String? = null): Map<String, String> {
    val headers = LinkedHashMap<String, String>()
    headers["User-Agent"] = HiTVBrowser.userAgent.ifBlank { DESKTOP_UA }
    headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    headers["Accept-Language"] = "en-US,en;q=0.9"
    referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
    if (url.contains(SITE_HOST, ignoreCase = true)) {
        cookiesFor(url)?.let { headers["Cookie"] = it }
    }
    return headers
}

/**
 * Page HTML: plain request first, hidden browser when Cloudflare stops it.
 */
internal suspend fun fetchHtml(url: String, referer: String? = null): String? {
    val plain = runCatching {
        withTimeoutOrNull(15_000L) {
            app.get(
                url,
                headers = siteHeaders(url, referer),
                interceptor = CloudflareKiller(),
                allowRedirects = true
            ).text
        }
    }.getOrNull()

    if (!isChallengeHtml(plain)) return plain

    val fromBrowser = HiTVBrowser.html(url, referer)
    if (!isChallengeHtml(fromBrowser)) return fromBrowser
    return plain ?: fromBrowser
}

internal suspend fun fetchDocument(url: String, referer: String? = null): Document? =
    fetchHtml(url, referer)?.let { html ->
        runCatching { Jsoup.parse(html, url) }.getOrNull()
    }

/**
 * Sends one video link to the app, with the headers that HiTV stream hosts
 * need: browser User-Agent, the page as Referer, and the site cookie when the
 * link is on the same domain.
 */
internal suspend fun MainAPI.emitMediaLink(
    url: String,
    referer: String,
    label: String? = null,
    callback: (ExtractorLink) -> Unit
) {
    if (url.isBlank() || !url.startsWith("http")) return
    val isHls = url.contains(".m3u8", ignoreCase = true) ||
        url.contains(".m3u", ignoreCase = true)
    val headers = LinkedHashMap<String, String>()
    headers["User-Agent"] = HiTVBrowser.userAgent.ifBlank { DESKTOP_UA }
    headers["Referer"] = referer
    if (referer.contains(SITE_HOST, ignoreCase = true)) {
        headers["Origin"] = "https://$SITE_HOST"
    }
    cookiesFor(url)?.let { headers["Cookie"] = it }

    callback(
        newExtractorLink(
            source = name,
            name = label ?: name,
            url = url,
            type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        ) {
            this.referer = referer
            this.headers = headers
            this.quality = getQualityFromName(url)
        }
    )
}

/**
 * One hidden WebView that is reused for every page, so Cloudflare's clearance
 * cookie stays valid. All calls run on the main thread and one page loads at a
 * time, because CloudStream asks for several pages at once.
 */
internal object HiTVBrowser {
    private val mutex = Mutex()

    @Volatile private var view: WebView? = null

    @Volatile var userAgent: String = ""

    /** HTML of [url] after JavaScript runs, or null on timeout. */
    suspend fun html(url: String, referer: String? = null, timeoutMs: Long = 45_000L): String? =
        mutex.withLock {
            val context = HiTVPlugin.appContext ?: return null
            try {
                withContext(Dispatchers.Main) { open(context, url, referer, timeoutMs) }
            } catch (_: Throwable) {
                null
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(context: Context): WebView {
        val webView = WebView(context)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        userAgent = webView.settings.userAgentString.orEmpty()
        CookieManager.getInstance().setAcceptCookie(true)
        webView.webViewClient = WebViewClient()
        return webView
    }

    private suspend fun open(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long
    ): String? {
        val webView = try {
            view ?: create(context).also { view = it }
        } catch (_: Throwable) {
            return null
        }
        try {
            val extra = HashMap<String, String>()
            if (!referer.isNullOrBlank()) extra["Referer"] = referer
            webView.loadUrl(url, extra)
        } catch (_: Throwable) {
            return null
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var best = ""
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            delay(1_500L)
            val html = readHtml(webView)
            if (html.isNullOrBlank()) continue
            if (html.length > best.length) best = html
            // A real page stops changing; a challenge page keeps changing.
            if (html == last && !isChallengeHtml(html) && html.length > 1_500) return html
            last = html
            if (!isChallengeHtml(html) && html.length > 2_000) return html
        }
        return best.ifBlank { null }
    }

    private suspend fun readHtml(webView: WebView): String? = suspendCancellableCoroutine { cont ->
        try {
            webView.evaluateJavascript(
                "(function(){try{return document.documentElement.outerHTML||''}catch(e){return ''}})()"
            ) { value ->
                if (cont.isActive) cont.resume(decodeJsString(value))
            }
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume(null)
        }
    }

    /** evaluateJavascript returns a JSON string literal; unwrap it. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            org.json.JSONObject("{\"v\":$raw}").optString("v", "")
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
