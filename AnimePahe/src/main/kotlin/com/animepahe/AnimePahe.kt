package com.animepahe

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import kotlin.coroutines.resume

data class AnimePaheSearchResponse(val total: Int? = null, val per_page: Int? = null, val current_page: Int? = null, val last_page: Int? = null, val data: List<AnimePaheAnime>? = null)
data class AnimePaheAnime(val id: Int? = null, val title: String? = null, val type: String? = null, val episodes: Int? = null, val status: String? = null, val season: String? = null, val year: Int? = null, val score: Double? = null, val poster: String? = null, val session: String? = null)
data class AnimePaheReleaseResponse(val total: Int? = null, val per_page: Int? = null, val current_page: Int? = null, val last_page: Int? = null, val data: List<AnimePaheEpisode>? = null)
data class AnimePaheEpisode(val id: Int? = null, val anime_id: Int? = null, val episode: Int? = null, val episode2: Int? = null, val edition: String? = null, val title: String? = null, val snapshot: String? = null, val disc: String? = null, val audio: String? = null, val duration: String? = null, val session: String? = null, val filler: Int? = null, val created_at: String? = null)

class AnimePahe(val context: Context, val prefs: SharedPreferences) : MainAPI() {
    override var mainUrl = "https://animepahe.pw"
    override var name = "AnimePahe"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Anime)

    var plugin: AnimePahePlugin? = null

    // One hidden WebView owns the CF session. Replaying cf_clearance into OkHttp fails
    // because Cloudflare binds it to the browser's TLS/HTTP2 fingerprint, so all
    // animepahe.pw traffic stays inside this WebView's same-origin JS context.
    private var webView: WebView? = null
    private var webHolder: FrameLayout? = null
    private val sessionLock = Mutex()

    // Image host is CF-gated and replaying cookies into Coil fails (fingerprint-bound),
    // so posters are fetched same-origin in a second hidden WebView and handed to Coil
    // as data URIs, which its built-in DataUriFetcher decodes.
    private val imageOrigin = "https://i.animepahe.pw"
    private var imageWv: WebView? = null
    private var imageHolder: FrameLayout? = null
    private val imageLock = Mutex()
    private val imageCache = mutableMapOf<String, String>()

    private fun isChallenge(body: String): Boolean {
        val b = body.lowercase()
        return listOf(
            "just a moment", "checking your browser", "cf-chl",
            "cf-browser-verification", "enable javascript and cookies",
            "attention required", "ray id", "cloudflare"
        ).any { b.contains(it) }
    }

    private suspend fun eval(wv: WebView, js: String): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            try {
                wv.evaluateJavascript(js) { cont.resume(it) }
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun clearStaleCfCookies() {
        runCatching {
            val cm = CookieManager.getInstance()
            listOf(mainUrl, mainUrl.replace("://", "://.")).forEach { url ->
                cm.setCookie(url, "cf_clearance=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT")
                cm.setCookie(url, "__cf_bm=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT")
            }
        }
    }

    private suspend fun newWebView(): WebView? = withContext(Dispatchers.Main) {
        try {
            // Plugin tests load plugins with a plain Context, no Activity. CloudStream's
            // own WebViewResolver also builds a detached WebView from getContext().
            val act = plugin?.activity
            val ctx = act?.applicationContext ?: context
            clearStaleCfCookies()
            val wv = WebView(ctx)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            // Cloudflare expects the device's default WebView UA; a custom one breaks the solve.
            wv.webViewClient = WebViewClient()
            runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true) }
            if (act != null) {
                // Turnstile needs a real viewport, not a 300x65 sliver; alpha 0 hides it.
                try {
                    val holder = FrameLayout(ctx)
                    val lp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    holder.alpha = 0f
                    holder.isClickable = false
                    holder.isFocusable = false
                    wv.isClickable = false
                    wv.isFocusable = false
                    holder.addView(wv, lp)
                    webHolder = holder
                    act.addContentView(holder, lp)
                    Log.i("AnimePahe", "WebView attached invisibly for CF solve; clearance_before=${hasCfClearance()}")
                } catch (e: Throwable) {
                    Log.i("AnimePahe", "WebView attach failed: ${e.message}")
                }
            } else {
                Log.i("AnimePahe", "No Activity; WebView detached for CF solve; clearance_before=${hasCfClearance()}")
            }
            wv.loadUrl(mainUrl)
            webView = wv
            wv
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun dropWebView() = withContext(Dispatchers.Main) {
        webView?.let { wv ->
            runCatching {
                wv.stopLoading()
                (webHolder?.parent as? ViewGroup)?.removeView(webHolder)
                wv.destroy()
            }
        }
        webView = null
        webHolder = null
    }

    private fun hasCfClearance(): Boolean = runCatching {
        CookieManager.getInstance().getCookie(mainUrl)?.contains("cf_clearance=") == true
    }.getOrDefault(false)

    private suspend fun waitClear(wv: WebView, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastState = ""
        while (System.currentTimeMillis() < deadline) {
            // evaluateJavascript already JSON-encodes the result; stringify would double-encode it.
            val state = eval(wv, "({t:document.title,b:(document.body&&document.body.innerText)||''})")
            if (state != null) {
                lastState = state
                try {
                    val o = JSONObject(state)
                    val title = o.optString("t")
                    val body = o.optString("b")
                    if (body.isNotBlank() && !isChallenge(title) && !isChallenge(body)) {
                        // WebView consumes touches even at alpha 0; stop intercepting once CF is done.
                        webHolder?.visibility = View.INVISIBLE
                        Log.i("AnimePahe", "CF cleared, cookie=${hasCfClearance()}")
                        return true
                    }
                } catch (_: Exception) {
                }
            }
            delay(400)
        }
        Log.i("AnimePahe", "waitClear timeout cookie=${hasCfClearance()} last=${lastState.take(160)}")
        return false
    }

    private suspend fun newImageWebView(): WebView? = withContext(Dispatchers.Main) {
        try {
            val act = plugin?.activity
            val ctx = act?.applicationContext ?: context
            val wv = WebView(ctx)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.webViewClient = WebViewClient()
            runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true) }
            if (act != null) {
                try {
                    val holder = FrameLayout(ctx)
                    val lp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    holder.alpha = 0f
                    holder.isClickable = false
                    holder.isFocusable = false
                    wv.isClickable = false
                    wv.isFocusable = false
                    holder.addView(wv, lp)
                    imageHolder = holder
                    act.addContentView(holder, lp)
                } catch (e: Throwable) {
                    Log.i("AnimePahe", "Image WebView attach failed: ${e.message}")
                }
            }
            wv.loadUrl(imageOrigin)
            imageWv = wv
            wv
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun dropImageWebView() = withContext(Dispatchers.Main) {
        imageWv?.let { wv ->
            runCatching {
                wv.stopLoading()
                (imageHolder?.parent as? ViewGroup)?.removeView(imageHolder)
                wv.destroy()
            }
        }
        imageWv = null
        imageHolder = null
    }

    private suspend fun waitImageReady(wv: WebView, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastState = ""
        while (System.currentTimeMillis() < deadline) {
            val state = eval(wv, "({o:location.origin,t:document.title,b:(document.body&&document.body.innerText)||''})")
            if (state != null) {
                lastState = state
                try {
                    val o = JSONObject(state)
                    val title = o.optString("t")
                    val body = o.optString("b")
                    if (o.optString("o") == imageOrigin && !isChallenge(title) && !isChallenge(body)) {
                        withContext(Dispatchers.Main) { imageHolder?.visibility = View.INVISIBLE }
                        return true
                    }
                } catch (_: Exception) {
                }
            }
            delay(400)
        }
        Log.i("AnimePahe", "Image host did not clear last=${lastState.take(160)}")
        return false
    }

    private suspend fun imageDataUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return imageLock.withLock {
            imageCache[url]?.let { cached -> if (cached.isEmpty()) null else cached }?.let { return@withLock it }
            var wv = imageWv
            if (wv == null || !waitImageReady(wv, 2_000L)) {
                wv = newImageWebView()
                if (wv == null) return@withLock null
                if (!waitImageReady(wv, 40_000L)) {
                    dropImageWebView()
                    return@withLock null
                }
            }
            val key = "apImg" + System.nanoTime().toString(36)
            val jsPath = JSONObject.quote(url)
            val js = """
                (function(){
                  window.$key=null;
                  fetch($jsPath,{credentials:'same-origin'})
                    .then(function(r){ if(!r.ok) throw 0; return r.blob(); })
                    .then(function(b){
                      var fr=new FileReader();
                      fr.onload=function(){ window.$key={v:fr.result} };
                      fr.onerror=function(){ window.$key={v:''} };
                      fr.readAsDataURL(b);
                    })
                    .catch(function(){ window.$key={v:''} });
                })();
            """.trimIndent()
            eval(wv, js)
            val deadline = System.currentTimeMillis() + 20_000
            var result: String? = null
            while (System.currentTimeMillis() < deadline) {
                val raw = eval(wv, "window.$key")
                if (raw != null && raw != "null" && raw != "undefined") {
                    try {
                        val v = JSONObject(raw).optString("v")
                        if (v.startsWith("data:image/")) result = v
                    } catch (_: Exception) {
                    }
                    break
                }
                delay(200)
            }
            eval(wv, "delete window.$key")
            imageCache[url] = result ?: ""
            result
        }
    }

    private suspend fun xhr(wv: WebView, path: String): String? {
        val key = "apRes" + System.nanoTime().toString(36)
        val jsPath = JSONObject.quote(path)
        val js = """
            (function(){
              window.$key=null;
              var x=new XMLHttpRequest();
              x.open('GET', $jsPath, true);
              x.setRequestHeader('X-Requested-With','XMLHttpRequest');
              x.timeout=15000;
              x.onload=function(){window.$key={s:x.status,b:x.responseText}};
              x.onerror=function(){window.$key={s:0,b:''}};
              x.ontimeout=function(){window.$key={s:0,b:''}};
              x.send();
            })();
        """.trimIndent()
        eval(wv, js)
        val deadline = System.currentTimeMillis() + 20_000
        var result: String? = null
        while (System.currentTimeMillis() < deadline) {
            val raw = eval(wv, "window.$key")
            if (raw != null && raw != "null" && raw != "undefined") {
                try {
                    val o = JSONObject(raw)
                    val status = o.optInt("s", 0)
                    val body = o.optString("b", "")
                    val shaped = if (path.startsWith("/api")) {
                        val t = body.trimStart()
                        t.startsWith("{") || t.startsWith("[")
                    } else {
                        body.contains("<")
                    }
                    if (status in 200..299 && shaped && !isChallenge(body)) result = body
                    else Log.i("AnimePahe", "Rejected $path status=$status prefix=${body.take(160)}")
                } catch (_: Exception) {
                }
                break
            }
            delay(200)
        }
        eval(wv, "delete window.$key")
        return result
    }

    private suspend fun cfGet(path: String): String? = sessionLock.withLock {
        for (attempt in 0 until 2) {
            var wv = webView
            // Existing WebView: quick health check. Fresh one: let the challenge finish.
            if (wv == null || !waitClear(wv, if (attempt == 0) 2_000L else 25_000L)) {
                wv = newWebView()
                if (wv == null) {
                    Log.i("AnimePahe", "No WebView context for $path")
                    continue
                }
                if (!waitClear(wv, 40_000L)) {
                    Log.i("AnimePahe", "Cloudflare did not clear for $path")
                    dropWebView()
                    continue
                }
            }
            val body = xhr(wv, path)
            if (body != null) return body
            Log.i("AnimePahe", "XHR failed for $path")
            dropWebView() // challenge likely renewed — start a clean session next attempt
        }
        null
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val body = cfGet("/api?m=search&q=${URLEncoder.encode(query, "UTF-8")}") ?: return emptyList()
        val parsed = try {
            ObjectMapper().registerKotlinModule().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false).readValue(body, AnimePaheSearchResponse::class.java)
        } catch (e: Exception) {
            Log.i("AnimePahe", "Parse failed for search: ${e.message} body=${body.take(200)}")
            null
        } ?: return emptyList()
        return parsed.data?.mapNotNull { a ->
            val session = a.session ?: return@mapNotNull null
            val title = a.title ?: return@mapNotNull null
            val posterUrl = imageDataUrl(a.poster) ?: a.poster
            newAnimeSearchResponse(title, "$mainUrl/anime/$session", TvType.Anime) {
                this.posterUrl = posterUrl
                this.year = a.year
            }
        } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val session = url.substringAfter("/anime/").substringBefore("?").trimEnd('/')
        if (session.isEmpty()) return null
        val html = cfGet("/anime/$session") ?: return null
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
            val body = cfGet("/api?m=release&id=$session&sort=episode_asc&page=$page") ?: break
            val parsed = try {
                ObjectMapper().registerKotlinModule().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false).readValue(body, AnimePaheReleaseResponse::class.java)
            } catch (_: Exception) {
                null
            } ?: break
            lastPage = parsed.last_page ?: page
            parsed.data?.forEach { ep ->
                val epSession = ep.session ?: return@forEach
                val epPoster = imageDataUrl(ep.snapshot) ?: ep.snapshot
                episodes.add(newEpisode("$mainUrl/play/$session/$epSession") {
                    this.name = ep.title?.ifBlank { null } ?: "Episode ${ep.episode ?: ""}".trim()
                    this.episode = ep.episode
                    this.posterUrl = epPoster
                })
            }
            page++
        } while (page <= lastPage && page <= 20)

        val seriesPoster = imageDataUrl(poster) ?: poster
        return newTvSeriesLoadResponse(title ?: session, url, TvType.Anime, episodes) {
            this.posterUrl = seriesPoster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val html = cfGet(data.removePrefix(mainUrl)) ?: return false
        val doc = Jsoup.parse(html)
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
                    userAgent = null,
                    useOkhttp = false,
                    timeout = 30_000L
                )
                val (request, requests) = resolver.resolveUsingWebView(url = kwikUrl, referer = mainUrl)
                val all = (listOfNotNull(request) + requests).map { it.url.toString() }
                val media = all.firstOrNull { it.contains(".m3u8") || it.contains(".mp4") }
                if (!media.isNullOrBlank()) {
                    val type = if (media.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    callback.invoke(newExtractorLink(name, name, media, type) {
                        // Vault CDN serves the HLS manifest and keys only to kwik.cx referers.
                        this.referer = "https://kwik.cx/"
                        this.quality = parseQuality(label)
                    })
                    resolved = true
                    continue
                }
            } catch (_: Exception) {
            }
            try {
                if (loadExtractor(kwikUrl, mainUrl, subtitleCallback, callback)) resolved = true
            } catch (_: Exception) {
            }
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
