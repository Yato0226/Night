package com.animepahe

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.suspendCoroutine
import kotlin.coroutines.resume
import okhttp3.Interceptor
import com.lagradost.nicehttp.NiceResponse
import okhttp3.Response
import org.jsoup.Jsoup
import java.util.concurrent.ConcurrentHashMap

data class AnimePaheSearchResponse(val total: Int? = null, val per_page: Int? = null, val current_page: Int? = null, val last_page: Int? = null, val data: List<AnimePaheAnime>? = null)
data class AnimePaheAnime(val id: Int? = null, val title: String? = null, val type: String? = null, val episodes: Int? = null, val status: String? = null, val season: String? = null, val year: Int? = null, val score: Double? = null, val poster: String? = null, val session: String? = null)
data class AnimePaheReleaseResponse(val total: Int? = null, val per_page: Int? = null, val current_page: Int? = null, val last_page: Int? = null, val data: List<AnimePaheEpisode>? = null)
data class AnimePaheEpisode(val id: Int? = null, val anime_id: Int? = null, val episode: Int? = null, val episode2: Int? = null, val edition: String? = null, val title: String? = null, val snapshot: String? = null, val disc: String? = null, val audio: String? = null, val duration: Int? = null, val session: String? = null, val filler: Int? = null, val created_at: String? = null)

class AnimePahe(val context: Context, val prefs: SharedPreferences) : MainAPI() {
    override var mainUrl = "https://animepahe.pw"
    override var name = "AnimePahe"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Anime)

    var plugin: AnimePahePlugin? = null

    private val interceptor = CfInterceptor()

    inner class CfInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val path = req.url.encodedPath
            val b = req.newBuilder()
            b.header("sec-ch-ua-mobile", "?1")
            b.header("sec-ch-ua-platform", "\"Android\"")
            if (path.startsWith("/api")) b.header("X-Requested-With", "XMLHttpRequest")
            val ua = prefs.getString("cf_user_agent", USER_AGENT) ?: USER_AGENT
            b.header("User-Agent", ua)
            b.header("Referer", "$mainUrl/")
            prefs.getString("cf_cookies", null)?.let { b.header("Cookie", it) }
            val resp = chain.proceed(b.build())
            val sets = resp.headers("Set-Cookie")
            if (sets.isNotEmpty()) mergeCookies(sets)
            if (resp.code in 200..299) markOk()
            return resp
        }
    }

    private fun mergeCookies(sets: List<String>) {
        val map = parseCookieMap(prefs.getString("cf_cookies", "") ?: "")
        for (s in sets) {
            val part = s.substringBefore(";").trim()
            val idx = part.indexOf('=')
            if (idx > 0) map[part.substring(0, idx)] = part.substring(idx + 1)
        }
        val joined = map.entries.joinToString("; ") { "${it.key}=${it.value}" }
        // dedup cf_clearance rewrite by token change
        val old = prefs.getString("cf_cookies", "")
        val newClearance = map["cf_clearance"]
        val oldClearance = parseCookieMap(old ?: "").getOrElse("cf_clearance") { null }
        val edit = prefs.edit()
        edit.putString("cf_cookies", joined)
        if (newClearance != null && newClearance != oldClearance) {
            edit.putLong("cf_saved_at", System.currentTimeMillis())
        }
        edit.apply()
    }

    private fun parseCookieMap(s: String): MutableMap<String, String> {
        val m = mutableMapOf<String, String>()
        s.split(";").forEach { p ->
            val t = p.trim(); val i = t.indexOf('=')
            if (i > 0) m[t.substring(0, i)] = t.substring(i + 1)
        }
        return m
    }

    private fun markOk() {
        val now = System.currentTimeMillis()
        val last = prefs.getLong("cf_last_ok_at", 0)
        if (now - last > 30_000) prefs.edit().putLong("cf_last_ok_at", now).apply()
    }

    private val lastSolve = ConcurrentHashMap<String, Long>()
    private suspend fun ensureSolved(url: String): Boolean {
        val now = System.currentTimeMillis()
        val last = lastSolve[mainUrl] ?: 0
        if (now - last < 30_000) return false
        lastSolve[mainUrl] = now
        // silent solve
        val silent = silentSolve()
        if (silent) return true
        // visible
        return visibleSolve()
    }

    private suspend fun silentSolve(): Boolean {
        return withContext(Dispatchers.Main) {
            try {
                val ctx = plugin?.activity?.applicationContext ?: context
                val wv = WebView(ctx)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                val ua = normalizeUa(USER_AGENT)
                wv.settings.userAgentString = ua
                wv.webViewClient = WebViewClient()
                wv.loadUrl(mainUrl)
                var cleared = false
                repeat(30) {
                    val snap = suspendCoroutine<String> { cont ->
                        wv.evaluateJavascript("document.title + ' ' + (document.body && document.body.innerText ? document.body.innerText : '')") { cont.resume(it ?: "\"\"") }
                    }
                    if (!snap.contains("Just a moment") && !snap.contains("cf-chl") && !snap.contains("cf-browser-verification")) {
                        cleared = true
                        return@repeat
                    }
                    kotlinx.coroutines.delay(500)
                }
                if (!cleared) return@withContext false
                val cookies = CookieManager.getInstance().getCookie(mainUrl)
                if (cookies != null && cookies.contains("cf_clearance")) {
                    saveSession(cookies, ua, 12 * 60 * 60 * 1000L)
                    true
                } else false
            } catch (_: Exception) { false }
        }
    }

    private fun normalizeUa(ua: String): String {
        var u = ua.replace("; wv", "").replace(Regex("Version/[^ ]*"), "")
        u = u.replace("Android TV", "Android")
        if (!u.contains("Mobile") && u.contains("Safari/")) u = u.replace("Safari/", "Mobile Safari/")
        return u
    }

    private fun saveSession(cookies: String, ua: String, ttl: Long) {
        val clamped = ttl.coerceIn(5 * 60 * 1000L, 12 * 60 * 60 * 1000L)
        prefs.edit()
            .putString("cf_cookies", cookies)
            .putString("cf_user_agent", ua)
            .putLong("cf_saved_at", System.currentTimeMillis())
            .putLong("cf_ttl_ms", clamped)
            .apply()
    }

    private suspend fun visibleSolve(): Boolean {
        val act = plugin?.activity ?: return false
        val deferred = CompletableDeferred<String?>()
        withContext(Dispatchers.Main) {
            val frag = AnimePaheCfDialog()
            frag.targetUrl = mainUrl
            frag.userAgent = normalizeUa(USER_AGENT)
            frag.deferred = deferred
            frag.show(act.supportFragmentManager, "cf")
        }
        val cookies = try { kotlinx.coroutines.withTimeout(60_000) { deferred.await() } } catch (_: Exception) { null }
        if (cookies != null && cookies.contains("cf_clearance")) {
            saveSession(cookies, normalizeUa(USER_AGENT), 12 * 60 * 60 * 1000L)
            return true
        }
        return false
    }

    private fun nearExpiry(): Boolean {
        val savedAt = prefs.getLong("cf_saved_at", 0)
        val ttl = prefs.getLong("cf_ttl_ms", 12 * 60 * 60 * 1000L)
        if (savedAt == 0L) return true
        return System.currentTimeMillis() - savedAt > (ttl * 0.75).toLong()
    }

    private suspend fun cfGet(path: String, headers: Map<String, String> = emptyMap()): NiceResponse? {
        val url = "$mainUrl$path"
        // near-expiry proactive
        if (nearExpiry()) ensureSolved(url)
        val resp = try { app.get(url, headers = headers + mapOf("user-agent" to (prefs.getString("cf_user_agent", USER_AGENT) ?: USER_AGENT)), referer = mainUrl, interceptor = interceptor) } catch (_: Exception) { null }
        if (resp != null && resp.code in 200..299) return resp
        if (resp != null && (resp.code == 403 || isChallenge(resp.text))) {
            if (ensureSolved(url)) {
                return try { app.get(url, headers = headers + mapOf("user-agent" to (prefs.getString("cf_user_agent", USER_AGENT) ?: USER_AGENT)), referer = mainUrl, interceptor = interceptor) } catch (_: Exception) { null }
            }
        }
        return resp
    }

    private fun isChallenge(body: String): Boolean = body.contains("Just a moment") || body.contains("cf-chl") || body.contains("cf-browser-verification")

    override suspend fun search(query: String): List<SearchResponse> {
        val resp = cfGet("/api?m=search&q=${java.net.URLEncoder.encode(query, "UTF-8")}", mapOf("X-Requested-With" to "XMLHttpRequest")) ?: return emptyList()
        val body = resp.text
        if (isChallenge(body)) return emptyList()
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
        val resp = cfGet("/anime/$session") ?: return null
        val html = resp.text
        if (isChallenge(html)) return null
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
            val r = cfGet("/api?m=release&id=$session&sort=episode_asc&page=$page", mapOf("X-Requested-With" to "XMLHttpRequest")) ?: break
            val body = r.text
            if (isChallenge(body)) break
            val parsed = try { ObjectMapper().registerKotlinModule().readValue(body, AnimePaheReleaseResponse::class.java) } catch (_: Exception) { null } ?: break
            lastPage = parsed.last_page ?: page
            parsed.data?.forEach { ep ->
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

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val resp = cfGet(data.removePrefix(mainUrl)) ?: return false
        val doc = Jsoup.parse(resp.text)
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
                val resolver = WebViewResolver(interceptUrl = Regex(""".*\.(mp4|m3u8).*"""), useOkhttp = false, timeout = 30_000L)
                val (request, requests) = resolver.resolveUsingWebView(url = kwikUrl, referer = mainUrl, headers = mapOf("user-agent" to USER_AGENT))
                val all = (listOfNotNull(request) + requests).map { it.url.toString() }
                val media = all.firstOrNull { it.contains(".m3u8") || it.contains(".mp4") }
                if (!media.isNullOrBlank()) {
                    val type = if (media.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    callback.invoke(newExtractorLink(name, name, media, type) { this.referer = mainUrl; this.quality = parseQuality(label) })
                    resolved = true
                    continue
                }
            } catch (_: Exception) { }
            try { if (loadExtractor(kwikUrl, mainUrl, subtitleCallback, callback)) resolved = true } catch (_: Exception) { }
        }
        return resolved
    }

    private fun parseQuality(label: String): Int {
        val m = Regex("""(\d+)\s*p""").find(label)
        val res = m?.groupValues?.get(1)?.toIntOrNull() ?: return 0
        return when { res <= 576 -> 480; res >= 800 -> 1080; else -> 720 }
    }
}