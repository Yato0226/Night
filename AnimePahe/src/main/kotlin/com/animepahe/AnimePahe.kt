package com.animepahe

import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.nicehttp.NiceResponse

import org.jsoup.Jsoup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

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
    var plugin: AnimePahePlugin? = null
    override var mainUrl = "https://animepahe.pw"
    override var name = "AnimePahe"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Anime)

    private val xhrHeaders = mapOf("X-Requested-With" to "XMLHttpRequest")
    private val cfKiller = CloudflareKiller()
    private fun parseCookies(s: String): Map<String, String> =
        s.split(";").mapNotNull { p ->
            val t = p.trim(); val i = t.indexOf('=')
            if (i > 0) t.substring(0, i) to t.substring(i + 1) else null
        }.toMap()

    private val cfCache = mutableMapOf<String, Pair<String, Long>>()
    private val CF_TTL = 3_600_000L

    private suspend fun cfAwareGet(url: String, headers: Map<String, String> = emptyMap(), referer: String? = mainUrl): NiceResponse? {
        val host = try { java.net.URL(url).host } catch (_: Exception) { url }
        val now = System.currentTimeMillis()
        cfCache[host]?.let { (c, t) -> if (now - t > CF_TTL) cfCache.remove(host) }
        // try cached cookies
        cfCache[host]?.first?.let { c ->
            try { val r = app.get(url, headers = headers, referer = referer ?: mainUrl, cookies = parseCookies(c)); if (!isCfChallenge(r.text, r.code)) return r } catch (_: Exception) { }
        }
        // normal with CloudflareKiller
        val r = try { app.get(url, headers = headers, referer = referer ?: mainUrl, interceptor = cfKiller) } catch (_: Exception) { return null }
        if (!isCfChallenge(r.text, r.code)) return r
        // visible solve
        val cookies = solveCfVisible(url) ?: return r
        cfCache[host] = cookies to now
        return try { app.get(url, headers = headers, referer = referer ?: mainUrl, cookies = parseCookies(cookies)) } catch (_: Exception) { r }
    }

    private fun isCfChallenge(body: String?, code: Int?): Boolean {
        if (code == 403) return true
        val b = body ?: return false
        return b.contains("cf-browser-verification") || b.contains("Just a moment") || b.contains("cf-chl")
    }

    private suspend fun solveCfVisible(url: String): String? {
        val act = plugin?.activity ?: return null
        val deferred = CompletableDeferred<String?>()
        val frag = AnimePaheCfDialog()
        frag.targetUrl = url
        frag.deferred = deferred
        act.runOnUiThread { frag.show(act.supportFragmentManager, "cf") }
        return try { withTimeout(120_000L) { deferred.await() } } catch (_: Exception) { null }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/api?m=search&q=${java.net.URLEncoder.encode(query, "UTF-8")}"
        val resp = cfAwareGet(url, xhrHeaders) ?: return emptyList()
        val parsed = try { resp.parsed<AnimePaheSearchResponse>() } catch (_: Exception) { null } ?: return emptyList()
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

        var title: String? = null
        var plot: String? = null
        var poster: String? = null
        try {
            val resp = cfAwareGet("$mainUrl/anime/$session")
            val doc = Jsoup.parse(resp?.text ?: "")
            title = doc.selectFirst("h1, .title, .anime-title")?.text()?.trim()
            plot = doc.selectFirst(".synopsis, .description, meta[name=description]")?.attr("content")?.trim()
                ?: doc.selectFirst(".synopsis, .description")?.text()?.trim()
            val posterEl = doc.selectFirst("img.poster, .poster img, meta[property=og:image]")
            poster = posterEl?.attr("content")?.ifBlank { posterEl.attr("src") }
        } catch (_: Exception) { }

        val episodes = mutableListOf<Episode>()
        var page = 1
        var lastPage = 1
        do {
            val rUrl = "$mainUrl/api?m=release&id=$session&sort=episode_asc&page=$page"
            val r = try { cfAwareGet(rUrl, xhrHeaders)?.parsed<AnimePaheReleaseResponse>() } catch (_: Exception) { null } ?: break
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
        val playResp = cfAwareGet(data)
        val playHtml = playResp?.text ?: ""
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
                // kwik.cx is separately CF-protected; solve inside WebView.
                val resolver = WebViewResolver(
                    interceptUrl = Regex(""".*\.(mp4|m3u8).*"""),
                    useOkhttp = false,
                    timeout = 30_000L
                )
                // Probe kwik with CF killer first; visible solve if challenged.
                val probe = try { app.get(kwikUrl, referer = mainUrl, interceptor = cfKiller) } catch (_: Exception) { null }
                if (probe != null && isCfChallenge(probe.text, probe.code)) {
                    val c = solveCfVisible(kwikUrl)
                    if (c != null) cfCache[kwikUrl] = c to System.currentTimeMillis()
                }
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