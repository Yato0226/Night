package com.miruro

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

class Miruro(val context: Context) : MainAPI() {
    override var mainUrl = "https://www.miruro.tv"
    override var name = "Miruro"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Anime)

    var plugin: MiruroPlugin? = null

    private var webView: WebView? = null
    private var webHolder: FrameLayout? = null

    private fun isChallenge(body: String): Boolean {
        val b = body.lowercase()
        return listOf(
            "just a moment", "attention required", "checking your browser",
            "enable javascript and cookies", "cf-browser-verification", "cf-chl",
            "ray id", "cloudflare", "performing security verification"
        ).any { b.contains(it) }
    }

    private suspend fun eval(wv: WebView, js: String): String? {
        var result: String? = null
        var done = false
        withContext(Dispatchers.Main) {
            try {
                wv.evaluateJavascript(js) { r -> result = r; done = true }
            } catch (_: Throwable) {
                done = true
            }
        }
        val deadline = System.currentTimeMillis() + 10_000
        while (!done && System.currentTimeMillis() < deadline) delay(50)
        return result
    }

    private suspend fun newWebView(): WebView? = withContext(Dispatchers.Main) {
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
                    webHolder = holder
                    act.addContentView(holder, lp)
                    Log.i("Miruro", "WebView attached invisibly for CF solve")
                } catch (e: Throwable) {
                    Log.i("Miruro", "WebView attach failed: ${e.message}")
                }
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

    private suspend fun waitClear(wv: WebView, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = eval(wv, "({t:document.title,b:(document.body&&document.body.innerText)||''})")
            if (state != null) {
                try {
                    val o = JSONObject(state)
                    val title = o.optString("t")
                    val body = o.optString("b")
                    if (body.isNotBlank() && !isChallenge(title) && !isChallenge(body)) {
                        withContext(Dispatchers.Main) { webHolder?.visibility = View.INVISIBLE }
                        Log.i("Miruro", "CF cleared")
                        return true
                    }
                } catch (_: Exception) {
                }
            }
            delay(400)
        }
        return false
    }

    private suspend fun ensureWebView(): WebView? {
        var wv = webView
        if (wv == null || !waitClear(wv, 2_000L)) {
            wv = newWebView()
            if (wv == null) return null
            if (!waitClear(wv, 40_000L)) {
                dropWebView()
                return null
            }
        }
        return wv
    }

    private suspend fun navigate(path: String, readyJs: String, timeoutMs: Long): String? {
        val wv = ensureWebView() ?: return null
        // The previous query's DOM still answers readyJs until the new document commits.
        val wrapped = """(function(){
            if ((location.pathname + location.search) !== ${JSONObject.quote(path)}) return '';
            return ($readyJs);
        })()"""
        withContext(Dispatchers.Main) { wv.loadUrl(mainUrl + path) }
        Log.i("Miruro", "navigate $path")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val res = eval(wv, wrapped)
            if (!res.isNullOrBlank() && res != "null" && res != "undefined" && res != "\"\"") {
                return res
            }
            delay(100)
        }
        Log.i("Miruro", "navigate timeout $path")
        return null
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val path = "/search?query=${URLEncoder.encode(query, "UTF-8")}&sort=-popularity"
        val js = """(function(){
            var out=[]; var seen={};
            document.querySelectorAll('a[href^="/watch/"]').forEach(function(a){
                var u=a.getAttribute('href');
                if(seen[u]) return; seen[u]=1;
                var img=a.querySelector('img');
                var alt=img?img.getAttribute('alt')||'':'';
                var t=alt.replace(/^Play\s+/i,'').trim();
                if(!t) t=(a.innerText||'').trim();
                var p=img?img.getAttribute('src')||'':'';
                out.push({u:u,t:t,p:p});
            });
            return out.length ? JSON.stringify(out) : '';
        })()"""
        val raw = navigate(path, "(${js.replace("\n", " ")})", 30_000L) ?: return emptyList()
        // evaluateJavascript returns a JSON-encoded string for a JS string result; unwrap once.
        val s = if (raw.startsWith("\"")) JSONObject("{\"a\":$raw}").optString("a") else raw
        val a = try { org.json.JSONArray(s) } catch (_: Exception) { org.json.JSONArray() }
        val result = mutableListOf<SearchResponse>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val u = o.optString("u")
            val t = o.optString("t")
            val p = o.optString("p")
            if (u.isBlank() || t.isBlank()) continue
            result.add(newAnimeSearchResponse(t, mainUrl + u, TvType.Anime) { posterUrl = p })
        }
        return result
    }

    override suspend fun load(url: String): LoadResponse? {
        val path = url.removePrefix(mainUrl)
        val js = """(function(){
            var t=(document.querySelector('h1')||{}).innerText||'';
            var d=''; var m=document.querySelector('meta[property="og:description"]'); if(m) d=m.getAttribute('content')||'';
            var p=''; var mi=document.querySelector('meta[property="og:image"]'); if(mi) p=mi.getAttribute('content')||'';
            var eps=[];
            document.querySelectorAll('button[data-episode-number]').forEach(function(b){
                eps.push({n:b.getAttribute('data-episode-number'), title:b.getAttribute('title')||''});
            });
            return JSON.stringify({t:t.trim(),d:d.trim(),p:p,eps:eps});
        })()"""
        val raw = navigate(path, "(${js.replace("\n", " ")})", 30_000L) ?: return null
        // readyJs returns the JSON string directly; navigate polls until non-empty
        fun parseRaw(s: String): JSONObject? = try { JSONObject(s) } catch (_: Exception) {
            // maybe wrapped in quotes
            try { JSONObject(org.json.JSONObject("{\"x\":$s}").optString("x")) } catch (_: Exception) { null }
        }
        var o = parseRaw(raw) ?: return null
        // Hydration: buttons render client-side; poll for them before re-reading metadata.
        val eps0 = o.optJSONArray("eps")
        if (eps0 == null || eps0.length() == 0) {
            val wv = ensureWebView()
            if (wv != null) {
                val deadline = System.currentTimeMillis() + 15_000L
                while (System.currentTimeMillis() < deadline) {
                    val cntRaw = eval(wv, "document.querySelectorAll('button[data-episode-number]').length")
                    val n = cntRaw?.trim()?.trim('"')?.toIntOrNull() ?: 0
                    if (n > 0) break
                    delay(200)
                }
                val raw2 = eval(wv, js)
                if (raw2 != null) {
                    val o2 = parseRaw(raw2)
                    if (o2 != null) o = o2
                }
            }
        }
        val title = o.optString("t").ifBlank { "Miruro" }
        val desc = o.optString("d")
        val poster = o.optString("p")
        val epsArr = o.optJSONArray("eps")
        val seen = mutableSetOf<Int>()
        val episodes = mutableListOf<Episode>()
        if (epsArr != null) {
            for (i in 0 until epsArr.length()) {
                val e = epsArr.optJSONObject(i) ?: continue
                val n = e.optString("n").toIntOrNull() ?: continue
                if (!seen.add(n)) continue
                val epTitle = e.optString("title")
                episodes.add(newEpisode("$url#ep=$n") {
                    name = epTitle.ifBlank { "Episode $n" }
                    episode = n
                })
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            posterUrl = poster
            plot = desc
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val epNum = Regex("""#ep=(\d+)""").find(data)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val watchUrl = data.substringBefore("#")
        val path = watchUrl.removePrefix(mainUrl)
        val readyJs = """(function(){return document.querySelector('button[data-episode-number="${epNum}"]') ? 'ready' : '';})()"""
        if (navigate(path, readyJs, 30_000L) == null) return false
        val wv = ensureWebView() ?: return false
        val hookJs = """(function(){
            if(window.__miruroHooked) return;
            window.__miruroHooked=true;
            window.__miruroSession=null;
            var orig=MessagePort.prototype.postMessage;
            MessagePort.prototype.postMessage=function(msg,transfer){
                try{
                    if(msg && msg.payload && msg.payload.session){
                        window.__miruroSession=msg.payload.session;
                    }
                }catch(e){}
                return orig.call(this,msg,transfer);
            };
        })()"""
        eval(wv, hookJs)
        eval(wv, """(function(){var b=document.querySelector('button[data-episode-number="${epNum}"]'); if(b){b.click(); return 'clicked';} return 'no-btn';})()""")
        Log.i("Miruro", "session captured wait")
        val initDeadline = System.currentTimeMillis() + 30_000L
        var lastSig: String? = null
        while (System.currentTimeMillis() < initDeadline && lastSig == null) {
            val raw = eval(wv, "window.__miruroSession")
            if (raw != null && raw != "null" && raw != "undefined") {
                try {
                    val s2 = if (raw.startsWith("\"")) org.json.JSONObject("{\"x\":$raw}").optString("x") else raw
                    val o = JSONObject(s2)
                    if (o.optString("status") == "ready") lastSig = raw
                } catch (_: Exception) { }
            }
            if (lastSig == null) delay(200)
        }
        val labelsRaw = eval(wv, "JSON.stringify(Array.from(document.querySelectorAll('[role=listbox] button[role=option]')).map(function(o){return o.innerText.trim()}))")
        val labels = try {
            val s2 = if (labelsRaw != null && labelsRaw.startsWith("\"")) org.json.JSONObject("{\"x\":$labelsRaw}").optString("x") else (labelsRaw ?: "")
            val a = org.json.JSONArray(s2)
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        } catch (_: Exception) { emptyList() }
        val emittedUrls = mutableSetOf<String>()
        var anyEmitted = false
        for (label in labels) {
            eval(wv, """(function(){var opts=Array.from(document.querySelectorAll('[role=listbox] button[role=option]')); var o=opts.find(function(x){return x.innerText.trim()=='${label.replace("'", "\\'")}';}); if(o){o.click(); return 'clicked';} return 'no';})()""")
            val pollDeadline = System.currentTimeMillis() + 10_000L
            var captured: JSONObject? = null
            while (System.currentTimeMillis() < pollDeadline) {
                val raw = eval(wv, "window.__miruroSession")
                if (raw != null && raw != "null" && raw != "undefined") {
                    try {
                        val s2 = if (raw.startsWith("\"")) org.json.JSONObject("{\"x\":$raw}").optString("x") else raw
                        val o = JSONObject(s2)
                        if (o.optString("status") == "ready") {
                            val sig = raw
                            if (sig != lastSig) { captured = o; lastSig = sig; break }
                        }
                    } catch (_: Exception) { }
                }
                delay(200)
            }
            if (captured == null) { Log.i("Miruro", "no new session for $label (skip)"); continue }
            val source = captured.optJSONObject("source")
            val streamUrl = source?.optString("url") ?: ""
            if (streamUrl.isNotBlank() && streamUrl.contains(".m3u8") && !emittedUrls.contains(streamUrl)) {
                emittedUrls.add(streamUrl)
                callback.invoke(newExtractorLink("Miruro", label, streamUrl, ExtractorLinkType.M3U8) {
                    this.referer = "https://strm.cx/"
                    this.headers = mapOf("Referer" to "https://strm.cx/", "Origin" to "https://strm.cx")
                })
                anyEmitted = true
                continue
            }
            val kind = source?.optString("kind") ?: ""
            if (kind == "playlist") {
                val master = source.optString("playlist")
                val playlistsObj = source.optJSONObject("playlists")
                if (master.isNotBlank() && playlistsObj != null) {
                    val uuid = java.util.UUID.randomUUID().toString()
                    var rewritten = master
                    var idx = 0
                    val blobUris = Regex("blob:https://www\\.miruro\\.tv/[0-9a-fA-F-]+").findAll(master).map { it.value }.distinct().toList()
                    for (blob in blobUris) {
                        val flat = playlistsObj.optString(blob)
                        if (flat.isBlank()) continue
                        val vPath = "/$uuid/variant-$idx.m3u8"
                        idx++
                        Companion.register(vPath, flat)
                        rewritten = rewritten.replace(blob, Companion.urlFor(vPath))
                    }
                    val mPath = "/$uuid/master.m3u8"
                    Companion.register(mPath, rewritten)
                    val loopUrl = Companion.urlFor(mPath)
                    if (!emittedUrls.contains(loopUrl)) {
                        emittedUrls.add(loopUrl)
                        callback.invoke(newExtractorLink("Miruro", label, loopUrl, ExtractorLinkType.M3U8) {
                            this.referer = "https://strm.cx/"
                            this.headers = mapOf("Referer" to "https://strm.cx/", "Origin" to "https://strm.cx")
                        })
                        anyEmitted = true
                    }
                }
            }
        }
        Log.i("Miruro", "loadLinks done")
        return anyEmitted
    }

    companion object {
        @Volatile var server: java.net.ServerSocket? = null
        @Volatile var port: Int = 0
        private val playlists = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun startServer(): Int? {
            try { server?.close() } catch (_: Exception) { }
            server = null; port = 0; playlists.clear()
            return try {
                val s = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
                s.reuseAddress = true; server = s; port = s.localPort
                val t = Thread {
                    while (!s.isClosed) {
                        try {
                            val c = s.accept()
                            Thread {
                                try {
                                    c.soTimeout = 5000
                                    val inr = c.getInputStream()
                                    val buf = ByteArray(4096)
                                    var n = inr.read(buf)
                                    val sb = StringBuilder()
                                    while (n > 0) {
                                        sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                                        if (sb.toString().contains("\r\n\r\n")) break
                                        n = inr.read(buf)
                                    }
                                    val req = sb.toString()
                                    val path = req.lineSequence().firstOrNull()?.split(" ")?.getOrNull(1) ?: "/"
                                    val body = playlists[path]
                                    val out = c.getOutputStream()
                                    if (body != null) {
                                        val b = body.toByteArray(Charsets.UTF_8)
                                        out.write("HTTP/1.1 200 OK\r\n".toByteArray())
                                        out.write("Content-Type: application/vnd.apple.mpegurl\r\n".toByteArray())
                                        out.write("Content-Length: ${b.size}\r\n".toByteArray())
                                        out.write("Connection: close\r\n\r\n".toByteArray())
                                        out.write(b)
                                    } else {
                                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    }
                                    out.flush()
                                } catch (_: Exception) { } finally { try { c.close() } catch (_: Exception) { } }
                            }.apply { isDaemon = true; start() }
                        } catch (_: Exception) { }
                    }
                }
                t.isDaemon = true; t.start(); port
            } catch (e: Exception) {
                Log.e("Miruro", "loopback server start failed: ${e.message}"); null
            }
        }
        fun register(path: String, text: String) { if (port == 0) startServer(); playlists[path] = text }
        fun urlFor(path: String): String = "http://127.0.0.1:$port$path"
    }
}
