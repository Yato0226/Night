package com.sweetfox

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.URLEncoder

class SweetFox(val context: Context) : MainAPI() {
    override var mainUrl = "https://sweetfox.st"
    override var name = "SweetFox"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    var plugin: SweetFoxPlugin? = null

    private val tmdb = "https://api.themoviedb.org/3"
    private val apiKey = "a46c50a0ccb1bafe2b15665df7fad7e1"

    data class SfItem(val type: String, val id: Int, val title: String, val poster: String?, val year: Int?)
    data class SfDetail(val title: String, val poster: String?, val plot: String, val year: Int?)

    companion object {
        private val QP = "?autoplay=true&chromecast=true&servericon=true&setting=true&pip=true&font=Roboto&fontcolor=ffffff&fontsize=20&opacity=0.5&primarycolor=ffffff&secondarycolor=0a0b0d&iconcolor=ffffff&skipintro=true&upnext=true&autonext=true"
        fun normalizeData(raw: String, mainUrl: String): String {
            var s = raw
            if (s.startsWith(mainUrl)) s = s.substring(mainUrl.length)
            return s.trimStart('/')
        }
        fun posterUrl(path: String?): String? {
            val p = path?.trim()
            if (p.isNullOrBlank() || p == "null") return null
            return "https://image.tmdb.org/t/p/w500$p"
        }
        // Ordered fan-out from kino.js SERVERS (har/HAR_ALL_EMBEDS.md). VidQueen/direct excluded per operator.
        fun buildEmbedUrls(data: String): List<Pair<String, String>> {
            val parts = normalizeData(data, "").split("/").filter { it.isNotEmpty() }
            val path = when (parts.getOrNull(0)) {
                "movie" -> parts.getOrNull(1)?.let { id -> "movie/$id" }
                "tv" -> {
                    val id = parts.getOrNull(1); val s = parts.getOrNull(2); val e = parts.getOrNull(3)
                    if (id != null && s != null && e != null) "tv/$id/$s/$e" else null
                }
                else -> null
            } ?: return emptyList()
            val tv = path.startsWith("tv/")
            val boltExtras = if (tv) "&nextEpisodeButton=false&episodesButton=false" else ""
            // shortcut: inferred brand() template, verify against live capture
            val vidgold = "https://player.vidgold.net/embed/$path$QP"
            // shortcut: inferred brand() template, verify against live capture
            val vidmario = "https://player.vidmario.net/embed/$path$QP"
            return listOf(
                "VidRift" to "https://embed.vidrift.net/embed/$path?brandColor=ffffff&hide=next,episodes",
                "Cinezo" to "https://player.cinezo.live/embed/$path",
                "VidCine" to "https://player.vidcine.net/embed/$path?autoplay=true&color=ffffff",
                "VidBolt" to "https://vidbolt.pro/$path?autoPlay=true&theme=ffffff$boltExtras",
                "Vidora" to "https://vidora.ac/$path?autoplay=true",
                "Vidlink Pro" to "https://vidlink.pro/$path?autoplay=true",
                "Vidup" to "https://vidup.to/$path?autoPlay=true",
                "VsEmbed" to "https://vsembed.ru/embed/$path",
                "VidGold" to vidgold,
                "VidMario" to vidmario,
            )
        }

        fun parseSearch(body: String): List<SfItem> {
            val arr = JSONObject(body).getJSONArray("results")
            val out = mutableListOf<SfItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val mt = o.optString("media_type")
                if (mt != "movie" && mt != "tv") continue
                val id = o.optInt("id")
                val title = o.optString("title").ifBlank { o.optString("name") }
                val poster = posterUrl(o.optString("poster_path"))
                val yearStr = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).take(4)
                val year = yearStr.toIntOrNull()
                out.add(SfItem(mt, id, title, poster, year))
            }
            return out
        }

        fun parseMovie(body: String): SfDetail {
            val o = JSONObject(body)
            val title = o.optString("title")
            val poster = posterUrl(o.optString("poster_path"))
            val plot = o.optString("overview")
            val year = o.optString("release_date").take(4).toIntOrNull()
            return SfDetail(title, poster, plot, year)
        }

        fun parseTv(body: String): SfDetail {
            val o = JSONObject(body)
            val title = o.optString("name")
            val poster = posterUrl(o.optString("poster_path"))
            val plot = o.optString("overview")
            val year = o.optString("first_air_date").take(4).toIntOrNull()
            return SfDetail(title, poster, plot, year)
        }

        fun parseSeason(body: String): List<Pair<Int, String>> {
            val o = JSONObject(body)
            val eps = o.optJSONArray("episodes") ?: org.json.JSONArray()
            val out = mutableListOf<Pair<Int, String>>()
            for (e in 0 until eps.length()) {
                val eo = eps.getJSONObject(e)
                out.add(eo.optInt("episode_number") to eo.optString("name"))
            }
            return out
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$tmdb/search/multi?api_key=$apiKey&query=${URLEncoder.encode(query, "UTF-8")}&include_adult=false"
        val body = app.get(url).text
        val out = mutableListOf<SearchResponse>()
        for (item in parseSearch(body)) {
            when (item.type) {
                "movie" -> out.add(newMovieSearchResponse(item.title, "movie/${item.id}", TvType.Movie) { this.posterUrl = item.poster; this.year = item.year })
                "tv" -> out.add(newTvSeriesSearchResponse(item.title, "tv/${item.id}", TvType.TvSeries) { this.posterUrl = item.poster; this.year = item.year })
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val data = normalizeData(url, mainUrl)
        val parts = data.split("/")
        val type = parts.getOrNull(0)
        val id = parts.getOrNull(1)
        if (type == "movie" && id != null) {
            val d = parseMovie(app.get("$tmdb/movie/$id?api_key=$apiKey&append_to_response=images,videos,credits,content_ratings,release_dates,keywords").text)
            return newMovieLoadResponse(d.title, url, TvType.Movie, "movie/$id") {
                this.posterUrl = d.poster; this.plot = d.plot; this.year = d.year
            }
        }
        val showBody = app.get("$tmdb/tv/$id?api_key=$apiKey").text
        val d = parseTv(showBody)
        val show = JSONObject(showBody)
        val seasons = show.optJSONArray("seasons") ?: org.json.JSONArray()
        val episodes = mutableListOf<Episode>()
        for (s in 0 until seasons.length()) {
            val sn = seasons.getJSONObject(s).optInt("season_number")
            if (sn <= 0) continue
            runCatching {
                val parsed = parseSeason(app.get("$tmdb/tv/$id/season/$sn?api_key=$apiKey").text)
                for ((num, name) in parsed) {
                    episodes.add(newEpisode("tv/$id/$sn/$num") { this.season = sn; this.episode = num; this.name = name })
                }
            }
        }
        return newTvSeriesLoadResponse(d.title, url, TvType.TvSeries, episodes) {
            this.posterUrl = d.poster; this.plot = d.plot; this.year = d.year
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        // 4 concurrent WebViews: bounds peak memory while keeping all ten near-concurrent.
        val gate = Semaphore(4)
        val emitLock = Mutex()
        val seen = HashSet<String>()
        var emitted = false
        coroutineScope {
            buildEmbedUrls(data).map { (label, embed) ->
                async {
                    val childJob = coroutineContext[kotlinx.coroutines.Job]
                    gate.withPermit {
                        // Resolver owns its 10s timeout; 12s is a backstop only.
                        runCatching {
                            withTimeout(12_000L) {
                                val resolver = WebViewResolver(
                                    interceptUrl = Regex("""(googlevideo\.com/videoplayback|.*\.(mp4|m3u8|mpd)(\?|$).*)"""),
                                    userAgent = null,
                                    useOkhttp = false,
                                    timeout = 10_000L
                                )
                                val (request, requests) = resolver.resolveUsingWebView(url = embed, referer = mainUrl)
                                (listOfNotNull(request) + requests).map { it.url.toString() }.firstOrNull {
                                    it.contains("videoplayback") || it.contains(".m3u8") || it.contains(".mpd") || it.contains(".mp4")
                                }
                            }
                        }.getOrElse { e ->
                            // A per-resolver timeout is a normal miss; real parent cancellation still propagates.
                            if (e is kotlinx.coroutines.CancellationException && childJob?.isCancelled == true) throw e
                            null
                        }
                    }?.let { media ->
                        if (media.isBlank()) return@let
                        emitLock.withLock {
                            if (!seen.add(media)) return@withLock
                            val origin = runCatching { java.net.URI(embed).let { "${it.scheme}://${it.authority}" } }.getOrDefault(mainUrl)
                            val referer = if (label == "VidRift") embed else origin
                            val type = if (media.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            callback(newExtractorLink("$name ($label)", label, media, type) {
                                this.referer = referer
                                this.headers = mapOf("Referer" to referer, "Origin" to origin)
                            })
                            emitted = true
                        }
                    }
                }
            }.awaitAll()
        }
        return emitted
    }
}