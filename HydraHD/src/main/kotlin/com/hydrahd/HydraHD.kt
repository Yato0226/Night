package com.hydrahd

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

class HydraHD(val context: Context) : MainAPI() {
    var plugin: HydraHDPlugin? = null
    override var mainUrl = "https://hydrahd.app"
    override var name = "HydraHD"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        const val UA =
            "Mozilla/5.0 (X11; Ubuntu; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

        // shortcut: build tag pinned from FOLLOWUP Q1; upgrade by decoding stage-2 MwkxhpxZvl.js string table if a deploy rotates it
        const val BUILD_TAG = "spv3-build-1787821613-50e5fc97c9dce367"

        private val TMDB_T = Regex("\"t\"\\s*:\\s*\"(\\d+)\"")
        private val TMDB_S = Regex("\"s\"\\s*:\\s*\"(\\d+)\"")
        private val TMDB_E = Regex("\"e\"\\s*:\\s*\"(\\d+)\"")

        /**
         * Whiskey stage-2 decrypt: key = SHA-256("spv3-data-response|build|pathname|token"),
         * blob = base64url(iv[0..12) || ciphertext+tag). Returns the backups JSON plaintext.
         */
        fun decryptWhiskeyData(dataUrl: String, blobText: String): String {
            val pathname = pathnameOf(dataUrl)
            val token = queryParam(dataUrl, "token") ?: ""
            val context = "spv3-data-response|$BUILD_TAG|$pathname|$token"
            val key = MessageDigest.getInstance("SHA-256").digest(context.toByteArray(Charsets.UTF_8))
            val blob = base64UrlDecode(blobText.trim())
            require(blob.size > 12) { "whiskey blob too short" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            return String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)
        }

        fun pathnameOf(url: String): String {
            val beforeQuery = url.substringBefore('?')
            return try {
                val u = URI(beforeQuery)
                if (u.isAbsolute) u.path ?: beforeQuery else beforeQuery
            } catch (e: Exception) {
                beforeQuery
            }
        }

        fun queryParam(url: String, key: String): String? {
            val q = url.substringAfter('?', "")
            for (part in q.split('&')) {
                if (part.startsWith("$key=")) {
                    return URLDecoder.decode(part.substringAfter('='), "UTF-8")
                }
            }
            return null
        }

        private fun base64UrlDecode(input: String): ByteArray {
            val out = mutableListOf<Byte>()
            var buffer = 0
            var bits = 0
            for (ch in input) {
                if (ch == '=') break
                val v = when (ch) {
                    in 'A'..'Z' -> ch - 'A'
                    in 'a'..'z' -> ch - 'a' + 26
                    in '0'..'9' -> ch - '0' + 52
                    '-', '+' -> 62
                    '_', '/' -> 63
                    else -> continue
                }
                buffer = (buffer shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.add(((buffer shr bits) and 0xFF).toByte())
                }
            }
            return out.toByteArray()
        }
    }

    private val uaHeaders = mapOf("User-Agent" to UA)
    private val xpassRefHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://play.xpass.top/"
    )
    private val xpassBothHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://play.xpass.top/",
        "Origin" to "https://play.xpass.top"
    )

    private suspend fun fetchText(url: String, headers: Map<String, String> = uaHeaders): String =
        app.get(url, headers = headers).text

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/index.php?menu=search&query=${URLEncoder.encode(query, "UTF-8")}"
        val doc = Jsoup.parse(fetchText(url))
        val out = mutableListOf<SearchResponse>()
        for (a in doc.select("figure.figured a.hthis")) {
            val href = a.attr("href").trim()
            if (href.isBlank()) continue
            val full = if (href.startsWith("http")) href else "$mainUrl/${href.trimStart('/')}"
            val card = a.parents().firstOrNull { it.tagName() == "figure" } ?: a
            val img = a.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: a.selectFirst(".title.detz")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: a.attr("title").removeSuffix(" online free").trim()
            if (title.isBlank()) continue
            val poster = img?.attr("data-src")?.trim()?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.trim()?.takeIf { it.startsWith("http") }
            val year = Regex("""\b(?:19|20)\d{2}\b""").find(card.text())?.value?.toIntOrNull()
            when {
                href.contains("/movie/") -> out.add(newMovieSearchResponse(title, full, TvType.Movie) {
                    this.posterUrl = poster; this.year = year
                })
                href.contains("/watchseries/") -> out.add(newTvSeriesSearchResponse(title, full, TvType.TvSeries) {
                    this.posterUrl = poster; this.year = year
                })
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val full = if (url.startsWith("http")) url else "$mainUrl/${url.trimStart('/')}"
        val html = fetchText(full)
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()
            ?.takeIf { it.isNotBlank() } ?: doc.title().trim()
        val poster = posterOf(doc)

        return when {
            full.contains("/season/") && full.contains("/episode/") -> {
                val (tmdb, s, e) = episodeIds(html, full)
                val epData = "tv|$tmdb|$s|$e"
                val episodes = listOf(newEpisode(epData) {
                    this.season = s; this.episode = e; this.name = "Episode $e"
                })
                newTvSeriesLoadResponse(title, full, TvType.TvSeries, episodes) {
                    this.posterUrl = poster; this.plot = plotOf(doc); this.year = yearOf(doc, "Year Started:", "Year:")
                }
            }
            full.contains("/watchseries/") -> {
                val episodes = doc.select("a.dynamic-ep-link[data-season][data-episode][data-slug]").mapNotNull { el ->
                    val s = el.attr("data-season").toIntOrNull() ?: return@mapNotNull null
                    val e = el.attr("data-episode").toIntOrNull() ?: return@mapNotNull null
                    val slug = el.attr("data-slug").trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val epUrl = "$mainUrl/watchseries/$slug-online-free/season/$s/episode/$e"
                    val epName = el.selectFirst(".tv_episode_name")?.text()
                        ?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
                        ?: "Episode $e"
                    newEpisode(epUrl) { this.season = s; this.episode = e; this.name = epName }
                }
                newTvSeriesLoadResponse(title, full, TvType.TvSeries, episodes) {
                    this.posterUrl = poster; this.plot = plotOf(doc); this.year = yearOf(doc, "Year Started:", "Year:")
                }
            }
            else -> {
                val tmdb = tmdbId(html, movie = true) ?: ""
                newMovieLoadResponse(title, full, TvType.Movie, "movie|$tmdb") {
                    this.posterUrl = poster; this.plot = plotOf(doc); this.year = yearOf(doc, "Year:", "Year Started:")
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ids = resolveIds(data) ?: return false
        if (ids.tmdb.isBlank()) return false

        val seen = HashSet<String>()
        var emitted = false
        var capturedSuburl: String? = null

        // 1) Cobalt (vidy.st) via WebView — emitted first so auto-switch starts here.
        val cobaltEmbed = if (ids.isTv) {
            "https://www.vidy.st/tv/${ids.tmdb}/${ids.s}/${ids.e}?color=DC2626&autoplay=true"
        } else {
            "https://www.vidy.st/movie/${ids.tmdb}?color=DC2626&autoplay=true"
        }
        resolveViaWebView(cobaltEmbed, Regex(""".*\.(mpd|m3u8)(\?|$).*"""))
            ?.takeIf { it.contains(".mpd") || it.contains(".m3u8") }
            ?.let { url ->
                if (seen.add(url)) {
                    val type = if (url.contains(".mpd")) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                    callback(newExtractorLink("HydraHD (Cobalt)", "Cobalt", url, type) {
                        referer = "https://www.vidy.st/"
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Referer" to "https://www.vidy.st/",
                            "Origin" to "https://www.vidy.st"
                        )
                    })
                    emitted = true
                }
            }

        // 2) Charlie (vidbolt.pro): plain-HTTP /api/resolve first (HAR-proven shape),
        //    WebViewResolver on the embed as fallback.
        val charlieHeaders = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://vidbolt.pro/",
            "Origin" to "https://vidbolt.pro"
        )
        val charliePlaylists = mutableListOf<String>()
        runCatching {
            withTimeoutOrNull(8_000L) {
                val resolveUrl = if (ids.isTv) {
                    "https://vidbolt.pro/api/resolve?type=tv&id=${ids.tmdb}&season=${ids.s}&episode=${ids.e}"
                } else {
                    "https://vidbolt.pro/api/resolve?type=movie&id=${ids.tmdb}"
                }
                val root = JSONObject(fetchText(resolveUrl, charlieHeaders))
                val found = mutableListOf<String>()
                collectM3u8(root, found)
                charliePlaylists.addAll(found.map { if (it.startsWith("http")) it else "https://vidbolt.pro${if (it.startsWith("/")) it else "/$it"}" }.distinct().take(4))
            }
        }
        if (charliePlaylists.isEmpty()) {
            val charlieEmbed = if (ids.isTv) {
                "https://vidbolt.pro/tv/${ids.tmdb}/${ids.s}/${ids.e}?autoPlay=true&nextEpisodeButton=false&episodesButton=false&audio=en"
            } else {
                "https://vidbolt.pro/movie/${ids.tmdb}?autoPlay=true&audio=en"
            }
            resolveViaWebView(charlieEmbed, Regex(""".*\.m3u8(\?|$).*"""))
                ?.takeIf { it.contains(".m3u8") }
                ?.let { charliePlaylists.add(it) }
        }
        for (url in charliePlaylists) {
            if (!seen.add(url)) continue
            val quality = Regex("""/(\d+p)/""").find(url.substringBefore('?'))?.groupValues?.get(1)
            val label = if (quality != null) "HydraHD (Charlie $quality)" else "HydraHD (Charlie)"
            callback(newExtractorLink(label, "Charlie", url, ExtractorLinkType.M3U8) {
                referer = "https://vidbolt.pro/"
                headers = charlieHeaders
            })
            emitted = true
        }

        // 3) Whiskey (play.xpass.top) demoted to last fallback. Failures here must
        //    not abort earlier sources; earlier failures must not abort Whiskey.
        try {
            val embedUrl = if (ids.isTv) {
                "https://play.xpass.top/e/tv/${ids.tmdb}/${ids.s}/${ids.e}?autostart=true"
            } else {
                "https://play.xpass.top/e/movie/${ids.tmdb}?autostart=true"
            }
            val embedHtml = fetchText(
                embedUrl,
                mapOf("User-Agent" to UA, "Referer" to "https://hydrahd.app/")
            )
            capturedSuburl = Regex("""var suburl="([^"]+)"""").find(embedHtml)?.groupValues?.get(1)
            val dataUrl = Regex("""var dataUrl="([^"]+)"""").find(embedHtml)?.groupValues?.get(1)
                ?: throw IllegalStateException("whiskey embed: no dataUrl")
            val absoluteDataUrl = if (dataUrl.startsWith("http")) dataUrl else "https://play.xpass.top$dataUrl"

            val blobText = fetchText(absoluteDataUrl, xpassRefHeaders)
            val plain = decryptWhiskeyData(dataUrl, blobText)
            val backups = JSONArray(plain)

            val entries = (0 until backups.length()).mapNotNull { i ->
                val o = backups.getJSONObject(i)
                val name = o.optString("name").trim()
                val path = o.optString("url").trim()
                if (name.isBlank() || path.isBlank()) null else name to path
            }
            val eligible = entries.filter { (name, _) -> !name.contains("TOK") && !name.contains("TIK") }
            val selected = (eligible.filter { it.first.startsWith("VIP") } +
                eligible.filter { !it.first.startsWith("VIP") }).take(6)

            val gate = Semaphore(4)
            val emitLock = Mutex()
            coroutineScope {
                selected.map { (name, path) ->
                    async {
                        val file = gate.withPermit {
                            try {
                                withTimeout(8_000L) {
                                    val playlistUrl = if (path.startsWith("http")) path else "https://play.xpass.top$path"
                                    val json = JSONObject(fetchText(playlistUrl, xpassBothHeaders))
                                    json.optJSONArray("playlist")?.optJSONObject(0)
                                        ?.optJSONArray("sources")?.optJSONObject(0)
                                        ?.optString("file")?.trim()?.takeIf { it.isNotBlank() }
                                }
                            } catch (e: TimeoutCancellationException) {
                                null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                null
                            }
                        } ?: return@async
                        emitLock.withLock {
                            if (!seen.add(file)) return@withLock
                            callback(newExtractorLink("HydraHD ($name)", name, file, ExtractorLinkType.M3U8) {
                                referer = "https://play.xpass.top/"
                                headers = mapOf(
                                    "Referer" to "https://play.xpass.top/",
                                    "Origin" to "https://play.xpass.top"
                                )
                            })
                            emitted = true
                        }
                    }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Whiskey is a fallback only; earlier sources (if any) still count.
        }

        if (!capturedSuburl.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(fetchText(capturedSuburl, uaHeaders))
                val seenSubs = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val entry = arr.getJSONObject(i)
                    if (entry.optString("status") != "cached") continue
                    val english = entry.optString("language").contains("english", ignoreCase = true) ||
                        entry.optString("label").contains("english", ignoreCase = true)
                    if (!english) continue
                    val path = entry.optString("url").trim()
                    if (path.isBlank()) continue
                    val full = if (path.startsWith("http")) path else "https://sub.1x2.space$path"
                    if (!seenSubs.add(full)) continue
                    subtitleCallback(
                        newSubtitleFile(
                            entry.optString("label").ifBlank { "English" },
                            full
                        )
                    )
                }
            }
        }
        return emitted
    }

    private data class Ids(val isTv: Boolean, val tmdb: String, val s: Int, val e: Int)

    private suspend fun resolveIds(data: String): Ids? {
        val parts = data.split("|")
        if (parts.size >= 2 && parts[0] == "movie" && parts[1].isNotBlank()) {
            return Ids(false, parts[1], 0, 0)
        }
        if (parts.size >= 4 && parts[0] == "tv") {
            val s = parts[2].toIntOrNull() ?: 1
            val e = parts[3].toIntOrNull() ?: 1
            return Ids(true, parts[1], s, e)
        }
        // Episode/movie page URL handed straight to loadLinks: resolve ids from that page.
        if (data.contains("/watchseries/") && data.contains("/season/")) {
            val html = runCatching { fetchText(data) }.getOrNull() ?: return null
            val (tmdb, s, e) = episodeIds(html, data)
            if (tmdb.isBlank()) return null
            return Ids(true, tmdb, s, e)
        }
        if (data.contains("/movie/")) {
            val html = runCatching { fetchText(data) }.getOrNull() ?: return null
            val tmdb = tmdbId(html, movie = true) ?: return null
            return Ids(false, tmdb, 0, 0)
        }
        return null
    }

    private suspend fun resolveViaWebView(embed: String, intercept: Regex): String? {
        val childJob = currentCoroutineContext()[Job]
        return try {
            withTimeout(18_000L) {
                val resolver = WebViewResolver(
                    interceptUrl = intercept,
                    userAgent = null,
                    useOkhttp = false,
                    timeout = 15_000L
                )
                val (request, requests) = resolver.resolveUsingWebView(url = embed, referer = mainUrl)
                (listOfNotNull(request) + requests).map { it.url.toString() }.firstOrNull()
            }
        } catch (e: CancellationException) {
            // Genuine parent cancellation propagates; a per-resolver timeout is a normal miss.
            if (childJob?.isCancelled == true) throw e
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun collectM3u8(node: Any?, out: MutableList<String>) {
        when (node) {
            is JSONObject -> for (key in node.keys()) collectM3u8(node.opt(key), out)
            is JSONArray -> for (i in 0 until node.length()) collectM3u8(node.opt(i), out)
            is String -> if (node.contains(".m3u8")) out.add(node)
        }
    }

    private fun posterOf(doc: Document): String? {
        val img = doc.select("img.hidden-xs").firstOrNull { it.attr("alt").trim().endsWith("poster") }
            ?: doc.selectFirst("img.hidden-xs")
        val src = img?.attr("src")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return if (src.startsWith("http")) src else "$mainUrl/${src.trimStart('/')}"
    }

    private fun plotOf(doc: Document): String {
        fun bad(t: String) = t.startsWith("Info:") || t.contains("FREE to register") || t.startsWith("Its FREE")
        doc.select("""p[style*="font-size:16px"]""")
            .map { it.text().trim() }
            .firstOrNull { it.isNotBlank() && !bad(it) }
            ?.let { return it }
        return doc.select("p").map { it.text().trim() }
            .filter { it.length > 40 && !bad(it) }
            .maxByOrNull { it.length } ?: ""
    }

    private fun yearOf(doc: Document, vararg labels: String): Int? {
        val text = doc.text()
        for (label in labels) {
            Regex(Regex.escape(label) + """\s*(\d{4})""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun anchoredScope(html: String, vararg anchors: String): String {
        for (anchor in anchors) {
            val idx = html.indexOf(anchor)
            if (idx >= 0) return html.substring(idx, minOf(html.length, idx + 600))
        }
        return html
    }

    private fun tmdbId(html: String, movie: Boolean): String? {
        val anchors = if (movie) arrayOf("mov_0.php") else arrayOf("tv_0.php", "auto_tv.php")
        return TMDB_T.find(anchoredScope(html, *anchors))?.groupValues?.get(1)
            ?: TMDB_T.find(html)?.groupValues?.get(1)
    }

    private fun episodeIds(html: String, url: String): Triple<String, Int, Int> {
        val scope = anchoredScope(html, "tv_0.php", "auto_tv.php")
        val tmdb = TMDB_T.find(scope)?.groupValues?.get(1)
            ?: TMDB_T.find(html)?.groupValues?.get(1) ?: ""
        val urlMatch = Regex("""/season/(\d+)/episode/(\d+)""").find(url)
        val s = TMDB_S.find(scope)?.groupValues?.get(1)?.toIntOrNull()
            ?: TMDB_S.find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: urlMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val e = TMDB_E.find(scope)?.groupValues?.get(1)?.toIntOrNull()
            ?: TMDB_E.find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: urlMatch?.groupValues?.get(2)?.toIntOrNull() ?: 1
        return Triple(tmdb, s, e)
    }
}
