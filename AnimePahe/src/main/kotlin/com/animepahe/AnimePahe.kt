package com.animepahe

import android.content.Context
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import kotlin.coroutines.resume

data class AnimePaheSearchResponse(
    val total: Int? = null,
    val per_page: Int? = null,
    val current_page: Int? = null,
    val last_page: Int? = null,
    val data: List<AnimePaheAnime>? = null
)

data class AnimePaheAnime(
    val id: Int? = null,
    val title: String? = null,
    val type: String? = null,
    val episodes: Int? = null,
    val status: String? = null,
    val season: String? = null,
    val year: Int? = null,
    val score: Double? = null,
    val poster: String? = null,
    val session: String? = null
)

data class AnimePaheReleaseResponse(
    val total: Int? = null,
    val per_page: Int? = null,
    val current_page: Int? = null,
    val last_page: Int? = null,
    val data: List<AnimePaheEpisode>? = null
)

data class AnimePaheEpisode(
    val id: Int? = null,
    val anime_id: Int? = null,
    val episode: Int? = null,
    val episode2: Int? = null,
    val edition: String? = null,
    val title: String? = null,
    val snapshot: String? = null,
    val disc: String? = null,
    val audio: String? = null,
    val duration: Int? = null,
    val session: String? = null,
    val filler: Int? = null,
    val created_at: String? = null
)

class AnimePahe : MainAPI() {
    override var mainUrl = "https://animepahe.pw"
    override var name = "AnimePahe"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Anime)

    var plugin: AnimePahePlugin? = null

    private var webView: WebView? = null

    private suspend fun ensureWebView(): WebView? = withContext(Dispatchers.Main) {
        webView?.let { return@withContext it }
        val ctx = plugin?.activity ?: return@withContext null
        val wv = WebView(ctx.applicationContext)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.userAgentString = USER_AGENT
        wv.webViewClient = WebViewClient()
        webView = wv
        wv.loadUrl(mainUrl)
        wv
    }

    private suspend fun waitForClear(wv: WebView): Boolean {
        repeat(120) {
            val title = withContext(Dispatchers.Main) { suspendCancellableCoroutine<String> { cont -> wv.evaluateJavascript("document.title") { cont.resume(it ?: "\"\"") } } }
            val body = withContext(Dispatchers.Main) { suspendCancellableCoroutine<String> { cont -> wv.evaluateJavascript("(document.body&&document.body.innerText)||''") { cont.resume(it ?: "\"\"") } } }
            if (!title.contains("Just a moment") && !title.contains("cf-chl") && !body.contains("Just a moment") && !body.contains("cf-chl")) return true
            kotlinx.coroutines.delay(500)
        }
        return false
    }

    private suspend fun fetch(path: String): String? {
        val wv = ensureWebView() ?: return null
        if (!waitForClear(wv)) return null
        val deferred = CompletableDeferred<String?>()
        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(
                """
                (function(){
                  window.__apRes = null;
                  var p = ${JSONObject().put("p", path)};
                  var x = new XMLHttpRequest();
                  x.open('GET', p.p, true);
                  x.setRequestHeader('X-Requested-With','XMLHttpRequest');
                  x.onload = function(){ window.__apRes = {s:x.status,b:x.responseText}; };
                  x.onerror = function(){ window.__apRes = {s:0,b:''}; };
                  x.send();
                })();
                """.trimIndent(), null)
        }
        // poll for __apRes
        repeat(120) {
            val res = withContext(Dispatchers.Main) { suspendCancellableCoroutine<String?> { cont -> wv.evaluateJavascript("window.__apRes") { cont.resume(it) } } }
            if (res != null && res != "null") {
                try {
                    val o = JSONObject(res)
                    val status = o.optInt("s", 0)
                    val body = o.optString("b", "")
                    if (status in 200..299 && !body.contains("Just a moment") && !body.contains("cf-chl") && !body.contains("cf-browser-verification")) {
                        deferred.complete(body)
                    } else {
                        deferred.complete(null)
                    }
                } catch (_: Exception) { deferred.complete(null) }
                return deferred.await()
            }
            kotlinx.coroutines.delay(500)
        }
        return null
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val body = fetch("/api?m=search&q=${java.net.URLEncoder.encode(query, "UTF-8")}") ?: return emptyList()
        val parsed = try { ObjectMapper().registerKotlinModule().readValue(body, AnimePaheSearchResponse::class.java) } catch (_: Exception) { null } ?: return emptyList()
        return parsed.data?.mapNotNull { a ->
            val session = a.session ?: return@mapNotNull null
            val title = a.title ?: return@mapNotNull null
            newAnimeSearchResponse(title, "$mainUrl/anime/$session", TvType.Anime) {
                this.posterUrl = a.poster
                this.year = a.year
            }
        } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val session = url.substringAfter("/anime/").substringBefore("?").trimEnd('/')
        if (session.isEmpty()) return null
        val html = fetch("/anime/$session") ?: return null
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("h1, .title, .anime-title")?.text()?.trim()
        val plot = doc.selectFirst(".synopsis, .description, meta[name=description]")?.attr("content")?.trim()
            ?: doc.selectFirst(".synopsis, .description")?.text()?.trim()
        val posterEl = doc.selectFirst("img.poster, .poster img, meta[property=og:image]")
        val poster = posterEl?.attr("content")?.ifBlank { posterEl.attr("src") }

        val episodes = mutableListOf<Episode>()
        var page = 1
        var lastPage = 1
        do {
            val body = fetch("/api?m=release&id=$session&sort=episode_asc&page=$page") ?: break
            val r = try { ObjectMapper().registerKotlinModule().readValue(body, AnimePaheReleaseResponse::class.java) } catch (_: Exception) { null } ?: break
            lastPage = r.last_page ?: page
            r.data?.forEach { ep ->
                val epSession = ep.session ?: return@forEach
                episodes.add(newEpisode("$mainUrl/play/$session/$epSession") {
                    this.name = ep.title ?: "Episode ${ep.episode ?: ""}".trim()
                    this.episode = ep.episode
                    this.posterUrl = ep.snapshot
                })
            }
            page++
        } while (page <= lastPage && page <= 20)

        return newTvSeriesLoadResponse(title ?: session, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val playHtml = fetch(data.removePrefix(mainUrl)) ?: ""
        val doc = Jsoup.parse(playHtml)
        val kwikLinks = mutableListOf<Pair<String, String>>()
        doc.select("[data-url]").forEach { el ->
            val u = el.attr("data-url")
            if (u.contains("kwik")) {
                val label = el.text().trim().ifBlank { el.attr("data-provider") }
                kwikLinks.add(u to label)
            }
        }
        if (kwikLinks.isEmpty()) {
            doc.select("a[href*='kwik']").forEach { el ->
                kwikLinks.add(el.attr("href") to el.text().trim())
            }
        }

        var resolved = false
        for ((kwikUrl, label) in kwikLinks) {
            try {
                val resolver = WebViewResolver(
                    interceptUrl = Regex(""".*\.(mp4|m3u8).*"""),
                    useOkhttp = false,
                    timeout = 30_000L
                )
                val (request, requests) = resolver.resolveUsingWebView(
                    url = kwikUrl,
                    referer = mainUrl,
                    headers = mapOf("user-agent" to USER_AGENT)
                )
                val all = (listOfNotNull(request) + requests).map { it.url.toString() }
                val media = all.firstOrNull { it.contains(".m3u8") || it.contains(".mp4") }
                if (!media.isNullOrBlank()) {
                    val type = if (media.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    callback.invoke(
                        newExtractorLink(name, name, media, type) {
                            this.referer = mainUrl
                            this.quality = parseQuality(label)
                        }
                    )
                    resolved = true
                    continue
                }
            } catch (_: Exception) { }
            try {
                if (loadExtractor(kwikUrl, mainUrl, subtitleCallback, callback)) resolved = true
            } catch (_: Exception) { }
        }
        return resolved
    }

    private fun parseQuality(label: String): Int {
        val m = Regex("""(\d+)\s*p""").find(label)
        val res = m?.groupValues?.get(1)?.toIntOrNull() ?: return 0
        return when {
            res <= 576 -> 480
            res >= 800 -> 1080
            else -> 720
        }
    }
}