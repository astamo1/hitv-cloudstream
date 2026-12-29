package com.hitv

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Document

/**
 * Links of one HiTV episode or movie.
 *
 * Steps, cheapest first:
 *  1. Read the watch page with the Cloudflare fallback (see HiTVCore).
 *  2. Take every player address in the page: iframes, data-* attributes,
 *     .m3u8 / .mp4 links and player tokens in the scripts.
 *  3. Send each address to CloudStream's extractor list.
 *  4. When nothing is found, open the page and each player in a hidden
 *     WebView and catch the stream request itself.
 *
 * Every link leaves with browser headers and the site cookie, because HiTV
 * stream hosts refuse a bare request.
 */

private val MEDIA_REGEX = Regex("""\.m3u8|\.mp4|\.m3u""")

private val CLICK_PLAY_SCRIPT = """
    (function() {
        try {
            ['.jw-icon-display','.play-button','.btn-play','.vjs-big-play-button',
             '.pd-play','[class*=play]','[id*=play]'].forEach(function(s){
                document.querySelectorAll(s).forEach(function(e){
                    try { e.click(); } catch (_) {}
                });
            });
            document.querySelectorAll('video').forEach(function(v){
                try { v.muted = true; v.play(); } catch (_) {}
            });
        } catch (_) {}
    })();
""".trimIndent()

// Hosts that are never a video player.
private val SKIP_HOSTS = listOf(
    "google", "gstatic", "cloudflare", "doubleclick", "googletagmanager",
    "google-analytics", "facebook", "yandex", "clarity.ms", "jquery",
    "bootstrap", "fontawesome", "hitvweb.org/_next", "cdn.jsdelivr"
)

private fun isSkipped(url: String): Boolean {
    val lower = url.lowercase()
    return SKIP_HOSTS.any { lower.contains(it) }
}

private fun isPlayable(url: String): Boolean {
    val lower = url.lowercase()
    return lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".m3u")
}

/** Addresses of the episode page itself, in the forms the site uses. */
private fun pageVariants(data: String): List<String> {
    val list = LinkedHashSet<String>()
    list.add(data)
    if (data.contains("episode=")) {
        list.add(data.replace("episode=", "ep="))
    }
    if (data.contains("episode=1")) {
        list.add(data.substringBefore("?"))
        list.add(data.replace("episode=1", "episode=0"))
    }
    if (!data.contains("season=")) {
        list.add(if (data.contains("?")) "$data&season=1" else "$data?season=1")
    }
    return list.toList()
}

internal suspend fun MainAPI.collectLinks(
    data: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    var found = false
    val players = LinkedHashSet<String>()

    for (page in pageVariants(data)) {
        val html = fetchHtml(page, mainUrl) ?: continue
        val doc = runCatching { org.jsoup.Jsoup.parse(html, page) }.getOrNull() ?: continue

        val media = LinkedHashSet<String>()
        collectFromPage(doc, page, media, players)

        for (url in media) {
            emitMediaLink(url, page, callback = callback)
            found = true
        }
        if (found) break
        if (players.isNotEmpty()) break
    }

    // Try the extractor list for every player address in the page.
    if (!found) {
        for (player in players.take(8)) {
            val ok = runCatching {
                loadExtractor(player, data, subtitleCallback, callback)
            }.getOrDefault(false)
            if (ok) found = true
        }
    }

    // Last step: run the page and the players in a hidden browser and catch
    // the stream request. Many HiTV players build the URL in JavaScript.
    if (!found) {
        val targets = LinkedHashSet<String>()
        targets.addAll(players.take(3))
        targets.addAll(pageVariants(data).take(2))
        for (target in targets) {
            if (catchWithWebView(target, data, subtitleCallback, callback)) {
                found = true
                break
            }
        }
    }

    return found
}

/** Reads one page and adds the media and player addresses it holds. */
private fun collectFromPage(
    doc: Document,
    pageUrl: String,
    media: MutableSet<String>,
    players: MutableSet<String>
) {
    fun add(rawIn: String?) {
        var raw = rawIn?.trim()?.replace("\\/", "/")?.replace("&amp;", "&") ?: return
        if (raw.startsWith("//")) raw = "https:$raw"
        if (raw.startsWith("/")) raw = BASE_URL.trimEnd('/') + raw
        if (!raw.startsWith("http")) return
        if (isSkipped(raw)) return
        if (isPlayable(raw)) media.add(raw) else players.add(raw)
    }

    doc.select("video[src], video source[src], audio[src]").forEach {
        add(it.attr("abs:src").ifBlank { it.attr("src") })
    }
    doc.select("video[data-src], video source[data-src], source[data-src]").forEach {
        add(it.attr("data-src"))
    }
    doc.select("iframe[src], iframe[data-src], embed[src], object[data]").forEach {
        add(
            it.attr("abs:src")
                .ifBlank { it.attr("abs:data-src") }
                .ifBlank { it.attr("src") }
                .ifBlank { it.attr("data-src") }
                .ifBlank { it.attr("data") }
        )
    }
    doc.select("[data-file], [data-url], [data-video], [data-source], [data-stream], [data-embed], [data-player]")
        .forEach { el ->
            for (attr in listOf(
                "data-file", "data-url", "data-video", "data-source",
                "data-stream", "data-embed", "data-player"
            )) {
                add(el.attr(attr))
            }
        }

    val html = doc.html()
    Regex("""https?:\\?/\\?/[^"'\s<>\\]+?\.(?:m3u8|mp4|m3u)(?:\?[^"'\s<>\\]*)?""")
        .findAll(html)
        .forEach { add(it.value.replace("\\/", "/")) }
    Regex("""["'](?:file|src|url|source|stream|video|link|hls|playlist)["']\s*:\s*["']([^"']+)["']""")
        .findAll(html)
        .forEach { add(it.groupValues[1]) }
    Regex("""(?:embedUrl|playerUrl|iframeUrl|videoUrl)\s*[:=]\s*["']([^"']+)["']""")
        .findAll(html)
        .forEach { add(it.groupValues[1]) }
    Regex("""["'](/[^"'\s]*(?:/embed/|/player/|/watch/)[^"'\s]*)["']""")
        .findAll(html)
        .forEach { add(it.groupValues[1]) }

    if (players.isEmpty() && media.isEmpty()) {
        // The page itself is the only player we know.
        players.add(pageUrl)
    }
}

/** Opens [playerUrl] in a hidden WebView and catches the stream request. */
private suspend fun MainAPI.catchWithWebView(
    playerUrl: String,
    referer: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val request = runCatching {
        WebViewResolver(
            interceptUrl = MEDIA_REGEX,
            userAgent = HiTVBrowser.userAgent.ifBlank { DESKTOP_UA },
            useOkhttp = false,
            script = CLICK_PLAY_SCRIPT,
            timeout = 45_000L
        ).resolveUsingWebView(playerUrl, referer = referer).first
    }.getOrNull() ?: return false

    val url = request.url.toString()
    if (url.isBlank() || isSkipped(url)) return false

    if (url.contains(".m3u8", ignoreCase = true)) {
        val links = runCatching {
            M3u8Helper.generateM3u8(name, url, referer = referer)
        }.getOrDefault(emptyList())
        if (links.isNotEmpty()) {
            links.forEach(callback)
            return true
        }
        emitMediaLink(url, referer, callback = callback)
        return true
    }
    if (isPlayable(url)) {
        emitMediaLink(url, referer, callback = callback)
        return true
    }
    return runCatching { loadExtractor(url, referer, subtitleCallback, callback) }.getOrDefault(false)
}
