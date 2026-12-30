package com.hitv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * HiTV core helpers.
 *
 * hitvweb.org answers plain HTTP clients with the Cloudflare "Just a moment..."
 * page. Every page is read the same way FaselHDX (cartoonyrepo) does it:
 *
 *  1. A cheap plain request first. It works when the device already holds a
 *     clearance cookie, and it is fast.
 *  2. When the plain request returns the challenge page, the URL is opened in
 *     one hidden WebView. The challenge passes by itself, and the finished
 *     page HTML is read back with JavaScript (see HiTVBrowser.kt).
 *
 * Cookies are copied onto the media links, because some HiTV stream hosts
 * return 403 (shown as error 2001 in the player) when the request has no
 * cookie and no Referer.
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
    android.webkit.CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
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

// ---------------------------------------------------------------------------
// Address helpers shared by the page reader and the link collector.
// ---------------------------------------------------------------------------

// Requests that are never a video stream or an API answer.
private val STATIC_REQUEST = Regex(
    """\.(js|mjs|css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf|eot|otf|map|vtt|srt|aac|m4s|ts|json|wasm)(\?|$)""",
    RegexOption.IGNORE_CASE
)

// Loads that never hold a video stream.
private val NOISE_HOSTS = listOf(
    "google", "gstatic", "googleapis", "cloudflare", "doubleclick",
    "googletagmanager", "google-analytics", "facebook", "yandex", "clarity.ms",
    "hotjar", "sentry", "jsdelivr", "unpkg", "cdnjs", "bootstrap",
    "fontawesome", "jquery", "clerk", "accounts.hitvweb"
)

internal fun isNoiseHost(url: String): Boolean {
    val lower = url.lowercase()
    if (lower.contains("hitvweb.org/_next")) return true
    return NOISE_HOSTS.any { lower.contains(it) }
}

internal fun stripQuery(url: String): String =
    url.substringBefore("#").substringBefore("?")

/** True for a direct video file address (.mp4, .m3u8, ...). */
internal fun isMediaFileUrl(url: String): Boolean {
    if (!url.startsWith("http", ignoreCase = true)) return false
    if (isNoiseHost(url)) return false
    val path = stripQuery(url).lowercase()
    return Regex("""\.(mp4|mkv|webm|mov|m4v|m3u8|m3u)$""").containsMatchIn(path)
}

/** Makes a relative or escaped address absolute. */
internal fun absolutizeUrl(rawIn: String?): String? {
    var raw = rawIn?.trim() ?: return null
    if (raw.isBlank()) return null
    if (raw.startsWith("data:") || raw.startsWith("blob:") || raw.startsWith("javascript:")) return null
    raw = raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
    if (raw.startsWith("//")) raw = "https:$raw"
    if (raw.startsWith("/")) raw = "https://$SITE_HOST$raw"
    if (!raw.startsWith("http", ignoreCase = true)) return null
    return raw
}

/** True when a request made by the page can be a stream or an API answer. */
internal fun isInterestingRequest(url: String): Boolean {
    if (!url.startsWith("http", ignoreCase = true)) return false
    if (isNoiseHost(url)) return false
    val path = stripQuery(url)
    if (STATIC_REQUEST.containsMatchIn(path) && !isMediaFileUrl(url)) return false
    return true
}
