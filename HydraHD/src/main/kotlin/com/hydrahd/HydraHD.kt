package com.hydrahd

import android.content.Context
import android.view.ViewGroup
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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
        val emitLock = Mutex()
        var emitted = false
        var capturedSuburl: String? = null

        suspend fun emitLink(link: ExtractorLink) {
            emitLock.withLock {
                if (!seen.add(link.url)) return@withLock
                callback(link)
                emitted = true
            }
        }

        val charlieHeaders = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://vidbolt.pro/",
            "Origin" to "https://vidbolt.pro"
        )
        val cobaltEmbed = if (ids.isTv) {
            "https://www.vidy.st/tv/${ids.tmdb}/${ids.s}/${ids.e}?color=DC2626&autoplay=true"
        } else {
            "https://www.vidy.st/movie/${ids.tmdb}?color=DC2626&autoplay=true"
        }
        val hydraVipEmbed = if (ids.isTv) {
            "https://embed.streamflix.one/embed/tv/${ids.tmdb}/${ids.s}/${ids.e}?episodes=false&nextbutton=false&autonext=false"
        } else {
            "https://embed.streamflix.one/embed/movie/${ids.tmdb}"
        }
        val alfaEmbed = if (ids.isTv) {
            "https://www.1src.org/embed/tv/${ids.tmdb}/${ids.s}/${ids.e}"
        } else {
            "https://www.1src.org/embed/movie/${ids.tmdb}"
        }
        val hydra1Embed = if (ids.isTv) {
            "https://ythd.org/embed/${ids.tmdb}/${ids.s}-${ids.e}/"
        } else {
            "https://ythd.org/embed/${ids.tmdb}/"
        }

        coroutineScope {
            // WebView chain: Cobalt -> HydraVip -> Alfa sequentially (one WebView at a time),
            // emitting each success as found. Runs parallel with Whiskey/Charlie/Apex.
            val webChain = async {
                // Cobalt (vidy.st), 45s window: keep both DASH and HLS as separate selectable rows.
                run {
                    val capture = MediaCapture()
                    driveWebView(
                        cobaltEmbed, 45_000L, capture,
                        onRequest = { u, cap ->
                            val path = u.substringBefore('?')
                            when {
                                path.endsWith(".mpd") && cap.mpdUrl == null -> {
                                    cap.mpdUrl = u
                                    Log.i("HydraHD", "cobalt intercepted mpd $path")
                                }
                                path.endsWith(".m3u8") && cap.m3u8Url == null -> {
                                    cap.m3u8Url = u
                                    if (cap.firstM3u8At == 0L) cap.firstM3u8At = System.currentTimeMillis()
                                    Log.i("HydraHD", "cobalt intercepted $path")
                                }
                            }
                        },
                        isDone = { cap ->
                            cap.mpdUrl != null ||
                                (cap.m3u8Url != null && cap.firstM3u8At != 0L &&
                                    System.currentTimeMillis() - cap.firstM3u8At >= 6_000L)
                        },
                        timeoutMsg = "cobalt timeout no media intercepted"
                    )
                    val cobaltHeaders = mapOf(
                        "User-Agent" to UA,
                        "Referer" to "https://www.vidy.st/",
                        "Origin" to "https://www.vidy.st"
                    )
                    capture.mpdUrl?.let { url ->
                        emitLink(newExtractorLink("HydraHD (Cobalt)", "Cobalt", url, ExtractorLinkType.DASH) {
                            referer = "https://www.vidy.st/"
                            headers = cobaltHeaders
                        })
                    }
                    capture.m3u8Url?.let { url ->
                        emitLink(newExtractorLink("HydraHD (Cobalt HLS)", "Cobalt HLS", url, ExtractorLinkType.M3U8) {
                            referer = "https://www.vidy.st/"
                            headers = cobaltHeaders
                        })
                    }
                }
                // HydraVip (embed.streamflix.one), 45s visible+interactive: capture .mpd on any host (second passive backend) or /v/ token URL.
                run {
                    val capture = MediaCapture()
                    var mintLogged = false
                    driveWebView(
                        hydraVipEmbed, 45_000L, capture,
                        onRequest = { u, cap ->
                            if (u.contains("/mint/start")) {
                                if (!mintLogged) {
                                    mintLogged = true
                                    Log.i("HydraHD", "hydravip mint/start seen")
                                }
                            } else if (cap.url == null) {
                                val uri = runCatching { URI(u) }.getOrNull()
                                when {
                                    uri?.path?.substringBefore('?')?.endsWith(".mpd") == true -> {
                                        cap.url = u
                                        cap.isMpd = true
                                        Log.i("HydraHD", "hydravip intercepted mpd host=${uri.host}")
                                    }
                                    uri?.host == "embed.streamflix.one" && uri.path?.startsWith("/v/") == true -> {
                                        cap.url = u
                                        Log.i("HydraHD", "hydravip intercepted host=embed.streamflix.one path=/v/${u.substringAfter("/v/").take(8)}…")
                                    }
                                }
                            }
                        },
                        isDone = { it.url != null },
                        timeoutMsg = "hydravip timeout no media intercepted",
                        interactive = true,
                        stateTag = "hydravip"
                    )
                    capture.url?.let { url ->
                        val type = if (capture.isMpd) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                        emitLink(newExtractorLink("HydraHD (HydraVip)", "HydraVip", url, type) {
                            headers = mapOf(
                                "Origin" to "https://embed.streamflix.one",
                                "User-Agent" to UA
                            )
                        })
                    }
                }
                // Alfa chain (1src -> ythd -> stellar -> oceanic), 15s best-effort:
                // emit only on a real .mpd/.m3u8/.mp4 request; plp/staticp/image URLs never emitted.
                run {
                    val capture = MediaCapture()
                    driveWebView(
                        alfaEmbed, 15_000L, capture,
                        onRequest = { u, cap ->
                            val path = u.substringBefore('?')
                            if (cap.url == null && (path.endsWith(".mpd") || path.endsWith(".m3u8") || path.endsWith(".mp4"))) {
                                cap.url = u
                                Log.i("HydraHD", "alfa intercepted ${u.substringBefore('?')}")
                            }
                        },
                        isDone = { it.url != null },
                        timeoutMsg = "alfa timeout"
                    )
                    capture.url?.let { url ->
                        val type = when {
                            url.substringBefore('?').endsWith(".mpd") -> ExtractorLinkType.DASH
                            url.substringBefore('?').endsWith(".m3u8") -> ExtractorLinkType.M3U8
                            else -> ExtractorLinkType.VIDEO
                        }
                        emitLink(newExtractorLink("HydraHD (Alfa)", "Alfa", url, type) {
                            referer = "https://www.1src.org/"
                            headers = mapOf(
                                "Referer" to "https://www.1src.org/",
                                "Origin" to "https://www.1src.org"
                            )
                        })
                    }
                }
                // Hydra1 (ythd.org direct, same stellar/oceanic backend as Alfa), 15s best-effort:
                // emit only on a real .mpd/.m3u8/.mp4 request, as Alfa above.
                run {
                    val capture = MediaCapture()
                    driveWebView(
                        hydra1Embed, 15_000L, capture,
                        onRequest = { u, cap ->
                            val path = u.substringBefore('?')
                            if (cap.url == null && (path.endsWith(".mpd") || path.endsWith(".m3u8") || path.endsWith(".mp4"))) {
                                cap.url = u
                                Log.i("HydraHD", "hydra1 intercepted ${u.substringBefore('?')}")
                            }
                        },
                        isDone = { it.url != null },
                        timeoutMsg = "hydra1 timeout"
                    )
                    capture.url?.let { url ->
                        val type = when {
                            url.substringBefore('?').endsWith(".mpd") -> ExtractorLinkType.DASH
                            url.substringBefore('?').endsWith(".m3u8") -> ExtractorLinkType.M3U8
                            else -> ExtractorLinkType.VIDEO
                        }
                        emitLink(newExtractorLink("HydraHD (Hydra1)", "Hydra1", url, type) {
                            referer = "https://ythd.org/"
                            headers = mapOf(
                                "Referer" to "https://ythd.org/",
                                "Origin" to "https://ythd.org"
                            )
                        })
                    }
                }
            }
            val charlieDeferred = async { resolveCharlie(ids, charlieHeaders) }
            val apexDeferred = async { resolveApex(ids) }
            val whiskeyDeferred = async {
                resolveWhiskey(ids) { capturedSuburl = it }
            }

            // Emit Whiskey as soon as ready (ordered, VIP-first), then Charlie, then Apex.
            // Cobalt/HydraVip/Alfa emit from the WebView chain as found.
            for ((name, file) in whiskeyDeferred.await()) {
                emitLink(newExtractorLink("HydraHD ($name)", name, file, ExtractorLinkType.M3U8) {
                    referer = "https://play.xpass.top/"
                    headers = mapOf(
                        "Referer" to "https://play.xpass.top/",
                        "Origin" to "https://play.xpass.top"
                    )
                })
            }
            for (url in charlieDeferred.await()) {
                val quality = Regex("""/(\d+p)/""").find(url.substringBefore('?'))?.groupValues?.get(1)
                val label = if (quality != null) "HydraHD (Charlie $quality)" else "HydraHD (Charlie)"
                emitLink(newExtractorLink(label, "Charlie", url, ExtractorLinkType.M3U8) {
                    referer = "https://vidbolt.pro/"
                    headers = charlieHeaders
                })
            }
            apexDeferred.await()?.let { url ->
                emitLink(newExtractorLink("HydraHD (Apex)", "Apex", url, ExtractorLinkType.M3U8) {
                    referer = "https://vixsrc.to/"
                    headers = mapOf("Referer" to "https://vixsrc.to/")
                })
            }
            webChain.await()
        }

        val suburl = capturedSuburl
        if (!suburl.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(fetchText(suburl, uaHeaders))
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

    private suspend fun resolveApex(ids: Ids): String? {
        // Apex/Hydra2 (vixsrc.to), HAR2-proven shapes; fail-gracefully (SIN egress 403s, device may pass).
        try {
            val headers = mapOf("User-Agent" to UA, "Referer" to "https://www.1src.org/")
            val pageUrl = if (ids.isTv) {
                "https://vixsrc.to/tv/${ids.tmdb}/${ids.s}/${ids.e}?primaryColor=B20710&autoplay=true"
            } else {
                "https://vixsrc.to/movie/${ids.tmdb}?primaryColor=B20710&autoplay=true"
            }
            runCatching { fetchText(pageUrl, headers) }
            val apiUrl = if (ids.isTv) {
                "https://vixsrc.to/api/tv/${ids.tmdb}/${ids.s}/${ids.e}?primaryColor=B20710&autoplay=true"
            } else {
                "https://vixsrc.to/api/movie/${ids.tmdb}?primaryColor=B20710&autoplay=true"
            }
            val src = JSONObject(fetchText(apiUrl, headers)).optString("src").trim()
                .takeIf { it.isNotBlank() } ?: return null
            val embedUrl = if (src.startsWith("http")) src else "https://vixsrc.to${if (src.startsWith("/")) src else "/$src"}"
            val html = fetchText(embedUrl, headers)

            // window.masterPlaylist params+url
            val mpScope = html.substringAfter("window.masterPlaylist", "").take(800)
            fun mpParam(key: String): String? =
                Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(mpScope)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            val masterUrl = mpParam("url")

            // window.streams array (bracket-depth extraction), active entry first
            var baseUrl: String? = null
            val streamsIdx = html.indexOf("window.streams")
            if (streamsIdx >= 0) {
                val arrStart = html.indexOf('[', streamsIdx)
                if (arrStart >= 0) {
                    var depth = 0
                    var arrEnd = -1
                    for (i in arrStart until html.length) {
                        when (html[i]) {
                            '[' -> depth++
                            ']' -> { depth--; if (depth == 0) { arrEnd = i; break } }
                        }
                    }
                    if (arrEnd > arrStart) {
                        val arr = runCatching { JSONArray(html.substring(arrStart, arrEnd + 1)) }.getOrNull()
                        if (arr != null) {
                            var activeUrl: String? = null
                            var firstUrl: String? = null
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                val u = o.optString("url").trim().takeIf { it.isNotBlank() } ?: continue
                                if (firstUrl == null) firstUrl = u
                                if (o.optBoolean("active")) { activeUrl = u; break }
                            }
                            baseUrl = activeUrl ?: firstUrl
                        }
                    }
                }
            }
            baseUrl = baseUrl?.takeIf { it.isNotBlank() } ?: masterUrl ?: return null

            // HAR2 vixsrc f(e): append each non-blank masterPlaylist param, then lang=en
            val params = mutableListOf<String>()
            for (key in listOf("token", "expires", "asn")) {
                mpParam(key)?.let { params.add("$key=${URLEncoder.encode(it, "UTF-8")}") }
            }
            params.add("lang=en")
            val sep = if (baseUrl.contains('?')) "&" else "?"
            return baseUrl + sep + params.joinToString("&")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
    }

    private suspend fun resolveCharlie(ids: Ids, charlieHeaders: Map<String, String>): List<String> {
        // Plain HTTP only: the WebView fallback burned 15s on a 404 embed (SIN egress).
        val out = mutableListOf<String>()
        try {
            withTimeoutOrNull(8_000L) {
                val resolveUrl = if (ids.isTv) {
                    "https://vidbolt.pro/api/resolve?type=tv&id=${ids.tmdb}&season=${ids.s}&episode=${ids.e}"
                } else {
                    "https://vidbolt.pro/api/resolve?type=movie&id=${ids.tmdb}"
                }
                val root = JSONObject(fetchText(resolveUrl, charlieHeaders))
                val found = mutableListOf<String>()
                collectM3u8(root, found)
                out.addAll(found.map { if (it.startsWith("http")) it else "https://vidbolt.pro${if (it.startsWith("/")) it else "/$it"}" }.distinct().take(4))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // plain resolve failed; no fallback
        }
        return out
    }

    private suspend fun resolveWhiskey(ids: Ids, onSuburl: (String?) -> Unit): List<Pair<String, String>> {
        return try {
            val embedUrl = if (ids.isTv) {
                "https://play.xpass.top/e/tv/${ids.tmdb}/${ids.s}/${ids.e}?autostart=true"
            } else {
                "https://play.xpass.top/e/movie/${ids.tmdb}?autostart=true"
            }
            val embedHtml = fetchText(
                embedUrl,
                mapOf("User-Agent" to UA, "Referer" to "https://hydrahd.app/")
            )
            onSuburl(Regex("""var suburl="([^"]+)"""").find(embedHtml)?.groupValues?.get(1))
            val dataUrl = Regex("""var dataUrl="([^"]+)"""").find(embedHtml)?.groupValues?.get(1)
                ?: return emptyList()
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
            // Collect indexed results, then emit in selected (VIP-first) order — completion order raced VRK's /video/error placeholder ahead of VIP.
            val results = coroutineScope {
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
                        }
                        // shortcut: playlist.json sources[0].file can be a relative placeholder (e.g. /video/error); skip non-http files, upgrade if a legit relative file appears
                        if (file != null && file.startsWith("http")) name to file else null
                    }
                }.awaitAll()
            }
            results.filterNotNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    private var webView: android.webkit.WebView? = null
    private var webHolder: android.widget.FrameLayout? = null
    @Volatile private var interceptedMedia: String? = null

    private suspend fun eval(wv: android.webkit.WebView, js: String): String? {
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

    private suspend fun dropWebView() = withContext(NonCancellable + Dispatchers.Main) {
        webView?.let { wv ->
            runCatching {
                wv.stopLoading()
                (webHolder?.parent as? ViewGroup)?.removeView(webHolder)
                wv.destroy()
            }
        }
        webView = null
        webHolder = null
        interceptedMedia = null
    }

    private class MediaCapture {
        @Volatile var url: String? = null
        @Volatile var isMpd: Boolean = false
        @Volatile var mpdUrl: String? = null
        @Volatile var m3u8Url: String? = null
        var firstM3u8At: Long = 0L
    }

    private suspend fun driveWebView(
        embed: String,
        windowMs: Long,
        capture: MediaCapture,
        onRequest: (String, MediaCapture) -> Unit,
        isDone: (MediaCapture) -> Boolean,
        timeoutMsg: String,
        interactive: Boolean = false,
        holderAlpha: Float = 0f,
        stateTag: String? = null
    ): String? {
        val nudgeJs =
            "(()=>{const pb=document.querySelector('button.player__btn');if(pb){pb.click();return 'clicked:Play';}const btns=[...document.querySelectorAll('button,[role=button],[class*=play],[class*=check],[class*=verify],a')];const t=btns.find(e=>{const s=(e.innerText||e.textContent||'');return /quick check|verify|play|watch|click to/i.test(s)&&e.getClientRects().length;});if(t){t.click();return 'clicked:'+(t.innerText||t.textContent||'').slice(0,40);}const v=document.querySelector('video');if(!v)return 'novideo';v.muted=true;try{const p=v.play();if(p&&p.catch)p.catch(()=>{});}catch(e){}return 'paused:'+v.paused;})()"
        val clickJs =
            "document.querySelector('video')?.dispatchEvent(new MouseEvent('click',{bubbles:true}))"
        var wv: android.webkit.WebView? = null
        try {
            wv = withContext(Dispatchers.Main) {
                try {
                    // plugin file has no activity field; the load() Context is the Activity in practice.
                    val act = context as? android.app.Activity
                    val ctx = act?.applicationContext ?: context
                    val created = android.webkit.WebView(ctx)
                    created.settings.javaScriptEnabled = true
                    created.settings.domStorageEnabled = true
                    created.settings.userAgentString = UA
                    created.settings.mediaPlaybackRequiresUserGesture = false
                    created.webViewClient = object : android.webkit.WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: android.webkit.WebView?,
                            request: android.webkit.WebResourceRequest?
                        ): android.webkit.WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            runCatching { onRequest(u, capture) }
                            return null
                        }
                    }
                    runCatching { android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(created, true) }
                    if (act != null) {
                        try {
                            val holder = android.widget.FrameLayout(ctx)
                            val lp = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            holder.alpha = holderAlpha
                            holder.isClickable = interactive
                            holder.isFocusable = interactive
                            created.isClickable = interactive
                            created.isFocusable = interactive
                            holder.addView(created, lp)
                            webHolder = holder
                            act.addContentView(holder, lp)
                        } catch (e: Throwable) {
                            Log.i("HydraHD", "webview holder attach failed: ${e.message}")
                        }
                    }
                    created.loadUrl(embed)
                    webView = created
                    created
                } catch (e: Throwable) {
                    Log.i("HydraHD", "webview create failed: ${e.message}")
                    null
                }
            } ?: return null

            val deadline = System.currentTimeMillis() + windowMs
            var lastNudge = 0L
            var lastStateLog = 0L
            var clicked = false
            var clickedLogged = false
            while (System.currentTimeMillis() < deadline) {
                if (isDone(capture)) return capture.url
                val now = System.currentTimeMillis()
                if (now - lastNudge >= 3_000L) {
                    lastNudge = now
                    val state = eval(wv, nudgeJs)?.trim()?.removeSurrounding("\"")
                    if (state != null && state.startsWith("clicked:") && !clickedLogged) {
                        clickedLogged = true
                        Log.i("HydraHD", "webview nudge $state")
                    }
                    if (!clicked && state != null && state.contains("paused:true")) {
                        clicked = true
                        eval(wv, clickJs)
                    }
                }
                if (stateTag != null && now - lastStateLog >= 10_000L) {
                    lastStateLog = now
                    val state = eval(wv, "document.title+' | '+((document.body&&document.body.innerText)||'').slice(0,120)")
                    Log.i("HydraHD", timeoutMsg.substringBefore(" ") + " state: $state")
                }
                delay(400)
            }
            if (!isDone(capture)) Log.i("HydraHD", timeoutMsg)
            return capture.url
        } finally {
            dropWebView()
        }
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
