package com.cinemabz

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class TMDBPage(
    val results: List<TMDBResult>?,
    @JsonProperty("total_pages") val totalPages: Int?
)

data class TMDBResult(
    val id: Int?,
    val title: String?,
    val name: String?,
    @JsonProperty("media_type") val mediaType: String?,
    @JsonProperty("poster_path") val posterPath: String?,
    @JsonProperty("backdrop_path") val backdropPath: String?,
    @JsonProperty("release_date") val releaseDate: String?,
    @JsonProperty("first_air_date") val firstAirDate: String?,
    @JsonProperty("vote_average") val voteAverage: Double?
)

data class TMDBMovie(
    val id: Int?,
    val title: String?,
    val overview: String?,
    @JsonProperty("poster_path") val posterPath: String?,
    @JsonProperty("release_date") val releaseDate: String?,
    @JsonProperty("vote_average") val voteAverage: Double?
)

data class TMDBTV(
    val id: Int?,
    val name: String?,
    val overview: String?,
    @JsonProperty("poster_path") val posterPath: String?,
    @JsonProperty("first_air_date") val firstAirDate: String?,
    @JsonProperty("vote_average") val voteAverage: Double?,
    val seasons: List<TMDBSeasonData>?
)

data class TMDBSeasonData(
    @JsonProperty("season_number") val seasonNumber: Int?,
    @JsonProperty("episode_count") val episodeCount: Int?
)

data class CinemaStreamResponse(
    val stream: CinemaStreamUrl?
)

data class CinemaStreamUrl(
    val url: String?
)

data class TMDBExternalIds(
    @JsonProperty("imdb_id") val imdbId: String?
)

data class SeedResponse(
    val seed: String?,
    @JsonProperty("ttlMs") val ttlMs: Long?
)

class CinemaBZ : MainAPI() {
    override var mainUrl = "https://cinema.army"
    override var name = "CinemaBZ"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val DBG = false // debug logging on/off
        private val TMDB_API_KEYS = listOf(
            "ba3609ae60802e763dab999238caf96c",
            "f0d3b7ff352587cb2f778b691fa986f4",
            "51a2777c53398c9f3692d7b8188c538d",
            "01f649ccbb68c061f9128767b5bdf54f",
            "42f809b500b8e5a1cca4a0fa3bda68fb"
        )
        private const val HMAC_SECRET = "a2cfc9eaa2a3690b5d4f6b5f958dbdeae52a097283d375bd253ee7c7062524f5"
        private const val XOR_KEY = "f16a6b92fcd6eed3e9476297f893f2505c32f79bc6efef9b6c95496aa5914548"
        private const val IMG_BASE = "https://image.tmdb.org/t/p/w500"
        private const val SPEEDRACE_BASE = "https://api.speedracelight.com"
        private var tmdbKeyIndex = 0

        private fun nextTmdbKey(): String {
            return TMDB_API_KEYS[(++tmdbKeyIndex) % TMDB_API_KEYS.size]
        }

        private fun splitmix32(x: Int, tag: String = ""): Int {
            var v = x
            v = v xor (v ushr 16); val s1 = v
            v = v * 0x85EBCA6B.toInt(); val s2 = v
            v = v xor (v ushr 13); val s3 = v
            v = v * 0xC2B2AE35.toInt(); val s4 = v
            v = v xor (v ushr 16); val s5 = v
            if (DBG) Log.i("CinemaBZ", "SM32[$tag] in=$x  s1=$s1  s2=$s2  s3=$s3  s4=$s4  s5=$s5  out=$v")
            return v
        }

        private fun rotl(x: Int, n: Int): Int {
            val s = n and 31
            if (s == 0) return x
            return (x shl s) or (x ushr (32 - s))
        }

        private fun fnv1a(s: String): Int {
            var h = -2128831035 // 2166136261 as signed 32-bit
            for (c in s) {
                h = (h xor c.code) * 16777619
            }
            if (DBG) Log.i("CinemaBZ", "FNV1A seed=$s  h_pre=$h")
            val out = splitmix32(h, "fnv1a")
            if (DBG) Log.i("CinemaBZ", "FNV1A out=$out")
            return out
        }

        private fun buildMixer(seed: String, mediaId: Int): Triple<IntArray, Int, Set<Int>> {
            val fnh = fnv1a(seed)
            val smId = splitmix32(mediaId xor 0x9E3779B9.toInt(), "smId")
            val a0 = splitmix32(fnh xor smId, "a0")
            if (DBG) Log.i("CinemaBZ", "BMIX fnv1a=$fnh  smId=$smId  a0=$a0")
            val s = IntArray(61)
            val setSlots = mutableSetOf<Int>()
            var a = a0
            for (e in 0 until 8) {
                val t = ((a.toLong() and 0xFFFFFFFFL) % 61L).toInt()
                val aBefore = a
                val aRotl = rotl(a + 0x9E3779B9.toInt(), 7 + (7 and e))
                a = aRotl
                val slotVal = a xor splitmix32(a, "s[$e]")
                s[t] = slotVal
                setSlots.add(t)
                val aNext = splitmix32(a + t, "a_next[$e]")
                a = aNext
                if (DBG) Log.i("CinemaBZ", "BMIX[$e] t=$t  a_before=$aBefore  a_afterRotl=$aRotl  slotVal=$slotVal  a_next=$aNext")
            }
            val acc = splitmix32(0xA5A5A5A5.toInt() xor a, "acc")
            if (DBG) Log.i("CinemaBZ", "BMIX acc=$acc  setSlots=$setSlots")
            return Triple(s, acc, setSlots)
        }

        private fun generateKeystream(
            mixer: IntArray, setSlots: Set<Int>, acc: Int, length: Int
        ): ByteArray {
            val state = mixer.copyOf()
            val slotSet = setSlots.toMutableSet()
            var curAcc = acc
            val out = ByteArray(length)
            var pos = 0
            var counter = 0
            while (pos < length) {
                val n = ((curAcc.toLong() and 0xFFFFFFFFL) % 61L).toInt()
                val exists = n in slotSet
                val i = if (exists) -1 else 0
                val lVal = if (exists) state[n] else 0
                val mix = 0x9E3779B9.toInt() * (counter + 1)
                val aVal = lVal xor mix
                var d = ((curAcc xor aVal) or (curAcc and aVal and i))
                d = rotl(d + curAcc, 31 and n) xor rotl(curAcc, 31 and (n * 7))
                val dBefore = d
                curAcc = splitmix32(d + 0x9E3779B9.toInt(), "ks[$counter]")
                state[n] = curAcc
                slotSet.add(n)
                if (counter < 3 && DBG) {
                    Log.i("CinemaBZ", "KS[$counter] n=$n exists=$exists lVal=$lVal mix=$mix aVal=$aVal d=$dBefore curAcc=$curAcc")
                }
                out[pos++] = (curAcc and 0xFF).toByte()
                if (pos >= length) break
                out[pos++] = ((curAcc ushr 8) and 0xFF).toByte()
                if (pos >= length) break
                out[pos++] = ((curAcc ushr 16) and 0xFF).toByte()
                if (pos >= length) break
                out[pos++] = ((curAcc ushr 24) and 0xFF).toByte()
                counter++
            }
            if (DBG) {
                val first16 = out.take(16).joinToString(" ") { String.format("%02X", it) }
                Log.i("CinemaBZ", "KS first16: $first16")
            }
            return out
        }

        private fun speedraceDecrypt(encrypted: String, seed: String, mediaId: Int): String? {
            return try {
                val data = android.util.Base64.decode(encrypted, android.util.Base64.URL_SAFE)
                Log.i("CinemaBZ", "Decrypting ${data.size} bytes, seed=$seed, mediaId=$mediaId")
                val (mixer, acc, setSlots) = buildMixer(seed, mediaId)
                Log.i("CinemaBZ", "buildMixer: acc=$acc, slots=${setSlots.size}")
                val keystream = generateKeystream(mixer, setSlots, acc, data.size)
                val decrypted = ByteArray(data.size) { (data[it].toInt() xor keystream[it].toInt()).toByte() }
                val magic = byteArrayOf(109, 118, 109, 49) // "mv19"
                for (i in magic.indices) {
                    if (decrypted[i] != magic[i]) {
                        Log.w("CinemaBZ", "Bad magic byte $i: expected ${magic[i]}, got ${decrypted[i]}")
                        return null
                    }
                }
                val result = String(decrypted.copyOfRange(magic.size, decrypted.size), Charsets.UTF_8)
                Log.i("CinemaBZ", "Decrypted OK: ${result.take(80)}...")
                return result
            } catch (e: Exception) {
                Log.w("CinemaBZ", "speedraceDecrypt exception: ${e.message}")
                null
            }
        }
    }

    private fun hmacSha256(data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(HMAC_SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun xorDecrypt(encrypted: String): String {
        if (encrypted.isEmpty()) return ""
        if (encrypted.startsWith("http://") || encrypted.startsWith("https://")) return encrypted
        return try {
            val decoded = android.util.Base64.decode(encrypted, android.util.Base64.DEFAULT)
            decoded.mapIndexed { i, b ->
                (b.toInt() xor XOR_KEY[i % XOR_KEY.length].code).toChar()
            }.joinToString("")
        } catch (_: Exception) {
            encrypted
        }
    }

    private fun tmdbUrl(path: String): String {
        val sep = if (path.contains("?")) "&" else "?"
        return "https://api.themoviedb.org/3$path${sep}api_key=${nextTmdbKey()}&language=en-US"
    }

    private suspend inline fun <reified T> tmdbGet(path: String): T? {
        return try {
            app.get(tmdbUrl(path)).parsedSafe()
        } catch (_: Exception) { null }
    }

    private suspend fun getStreamUrl(
        tmdbId: Int, mediaType: String, season: Int? = null, episode: Int? = null
    ): String? {
        val minute = System.currentTimeMillis() / 60000
        val token = hmacSha256("$tmdbId:$minute")
        val headers = mapOf(
            "X-Stream-Token" to token,
            "Accept" to "application/json"
        )
        val path = if (mediaType == "tv") "tv/$tmdbId/$season/$episode" else "movie/$tmdbId"

        // Live player uses ngcloud; static dcloud CDN is down.
        for (server in listOf("ngcloud", "tcloud", "ipcloud")) {
            try {
                val url = "$mainUrl/api/$server/$path"
                Log.i("CinemaBZ", "HMAC request: $url")
                val resp = app.get(url, headers = headers, referer = mainUrl)
                val rawText = resp.text
                Log.i("CinemaBZ", "HMAC response (${server}): ${rawText.take(200)}")
                val data = try { JSONObject(rawText).let { CinemaStreamResponse(CinemaStreamUrl(it.optJSONObject("stream")?.optString("url"))) } } catch (_: Exception) { null }
                if (data == null || data.stream?.url == null) {
                    Log.w("CinemaBZ", "HMAC $server: failed to parse response")
                    continue
                }
                val streamUrl = data.stream.url
                Log.i("CinemaBZ", "HMAC $server: encrypted url=${streamUrl.take(80)}")
                val decrypted = xorDecrypt(streamUrl)
                Log.i("CinemaBZ", "HMAC $server: decrypted=${decrypted.take(80)}")
                if (decrypted.isNotEmpty()) return decrypted
            } catch (e: Exception) {
                Log.w("CinemaBZ", "HMAC $server exception: ${e.message}")
            }
        }
        return null
    }

    private suspend fun getSpeedraceStream(
        tmdbId: Int, isTv: Boolean, season: Int?, episode: Int?
    ): String? {
        return try {
            val (title, year, imdbId) = if (isTv) {
                val tv = tmdbGet<TMDBTV>("/tv/$tmdbId") ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: failed to get TV data for $tmdbId") }
                val ext = tmdbGet<TMDBExternalIds>("/tv/$tmdbId/external_ids")
                Triple(
                    tv.name?.trim() ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: TV name is null") },
                    tv.firstAirDate?.take(4)?.toIntOrNull(),
                    ext?.imdbId
                )
            } else {
                val movie = tmdbGet<TMDBMovie>("/movie/$tmdbId") ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: failed to get movie data for $tmdbId") }
                val ext = tmdbGet<TMDBExternalIds>("/movie/$tmdbId/external_ids")
                Triple(
                    movie.title?.trim() ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: movie title is null") },
                    movie.releaseDate?.take(4)?.toIntOrNull(),
                    ext?.imdbId
                )
            }

            val seedHeaders = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to "https://player.videasy.to",
                "Referer" to "https://player.videasy.to/",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
            )
            val seedRespRaw = app.get("$SPEEDRACE_BASE/seed",
                params = mapOf("mediaId" to tmdbId.toString()),
                headers = seedHeaders
            )
            val seedText = seedRespRaw.text
            Log.i("CinemaBZ", "Seed raw response: $seedText")
            val seedResp = try { JSONObject(seedText).let { SeedResponse(it.optString("seed"), it.optLong("ttlMs")) } } catch (_: Exception) { null }
                ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: seed response null, raw=$seedText") }
            val seed = seedResp.seed ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: seed field null") }
            Log.i("CinemaBZ", "getSpeedraceStream: seed=$seed, title=$title, tmdbId=$tmdbId")

            val params = mutableMapOf(
                "title" to title,
                "mediaType" to if (isTv) "tv" else "movie",
                "tmdbId" to tmdbId.toString(),
                "enc" to "2",
                "seed" to seed
            )
            if (year != null) params["year"] = year.toString()
            if (imdbId != null) params["imdbId"] = imdbId
            if (isTv && season != null) params["seasonId"] = season.toString()
            if (isTv && episode != null) params["episodeId"] = episode.toString()

            val encrypted = app.get("$SPEEDRACE_BASE/cdn/sources-with-title", params = params, headers = seedHeaders).text
            Log.i("CinemaBZ", "Got encrypted response: ${encrypted.take(50)}... (len=${encrypted.length})")
            val jsonStr = speedraceDecrypt(encrypted, seed, tmdbId) ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: decryption returned null") }
            val json = JSONObject(jsonStr)
            val sources = json.optJSONArray("sources") ?: return null.also { Log.w("CinemaBZ", "getSpeedraceStream: no sources in JSON") }
            for (i in 0 until sources.length()) {
                val source = sources.optJSONObject(i) ?: continue
                val url = source.optString("url", "")
                if (url.isNotEmpty()) return url
            }
            Log.w("CinemaBZ", "getSpeedraceStream: no non-empty URLs in sources")
            null
        } catch (e: Exception) {
            Log.w("CinemaBZ", "getSpeedraceStream exception: ${e.message}")
            null
        }
    }

    private fun resultToSearchResponse(result: TMDBResult): SearchResponse? {
        val type = when (result.mediaType) {
            "movie" -> TvType.Movie
            "tv" -> TvType.TvSeries
            else -> return null
        }
        val title = result.title?.trim() ?: result.name?.trim() ?: return null
        val id = result.id ?: return null
        val href = "$mainUrl/${result.mediaType}/$id"
        val poster = result.posterPath?.let { "$IMG_BASE$it" }
        val year = (result.releaseDate ?: result.firstAirDate)?.take(4)?.toIntOrNull()

        return if (type == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val pages = mutableListOf<HomePageList>()

        val categories = listOf(
            "/trending/movie/week?page=$page" to "Trending Movies",
            "/trending/tv/week?page=$page" to "Trending TV",
            "/movie/popular?page=$page" to "Popular Movies",
            "/tv/popular?page=$page" to "Popular TV",
            "/movie/top_rated?page=$page" to "Top Rated Movies",
            "/tv/top_rated?page=$page" to "Top Rated TV",
            "/movie/now_playing?page=$page" to "Now Playing",
            "/tv/airing_today?page=$page" to "Airing Today"
        )

        for ((cat, title) in categories) {
            val pageData = tmdbGet<TMDBPage>(cat) ?: continue
            val items = pageData.results?.mapNotNull { resultToSearchResponse(it) } ?: continue
            if (items.isNotEmpty()) {
                pages.add(HomePageList(title, items))
            }
        }

        return if (pages.isNotEmpty()) newHomePageResponse(pages) else null
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val pageData = tmdbGet<TMDBPage>("/search/multi?query=$query") ?: return emptyList()
        return pageData.results?.mapNotNull { resultToSearchResponse(it) } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val path = url.removePrefix(mainUrl)
        val segments = path.split("/").filter { it.isNotEmpty() }
        if (segments.size < 2) return null
        val mediaType = segments[0]
        val tmdbId = segments[1].toIntOrNull() ?: return null

        return if (mediaType == "tv") loadTVShow(tmdbId, url)
        else loadMovie(tmdbId, url)
    }

    private suspend fun loadMovie(tmdbId: Int, url: String): LoadResponse? {
        val movie = tmdbGet<TMDBMovie>("/movie/$tmdbId") ?: return null
        val title = movie.title?.trim() ?: return null
        val poster = movie.posterPath?.let { "$IMG_BASE$it" }
        val year = movie.releaseDate?.take(4)?.toIntOrNull()
        val plot = movie.overview?.trim('"')

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    private suspend fun loadTVShow(tmdbId: Int, url: String): LoadResponse? {
        val tv = tmdbGet<TMDBTV>("/tv/$tmdbId") ?: return null
        val title = tv.name?.trim() ?: return null
        val poster = tv.posterPath?.let { "$IMG_BASE$it" }
        val year = tv.firstAirDate?.take(4)?.toIntOrNull()
        val plot = tv.overview?.trim('"')

        val episodes = mutableListOf<Episode>()

        for (seasonData in tv.seasons.orEmpty()) {
            val seasonNum = seasonData.seasonNumber ?: continue
            if (seasonNum <= 0) continue
            val epCount = seasonData.episodeCount ?: continue
            if (epCount <= 0) continue
            for (epNum in 1..epCount) {
                episodes.add(
                    newEpisode(url) {
                        season = seasonNum
                        episode = epNum
                        data = "$url?s=$seasonNum&e=$epNum"
                    }
                )
            }
        }

        if (episodes.isEmpty()) {
            episodes.add(newEpisode(url) {
                season = 1
                episode = 1
                data = "$url?s=1&e=1"
            })
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val isTv = data.contains("/tv/")
        val tmdbId = if (isTv) {
            data.substringAfter("/tv/").substringBefore("?").toIntOrNull()
        } else {
            data.substringAfter("/movie/").substringBefore("?").toIntOrNull()
        } ?: return false

        val season = if (isTv) data.substringAfter("s=").substringBefore("&").toIntOrNull() else null
        val episode = if (isTv) data.substringAfter("e=").substringBefore("&").toIntOrNull() else null
        val mediaType = if (isTv) "tv" else "movie"

        var streamUrl = getStreamUrl(tmdbId, mediaType, season, episode)
        if (streamUrl != null) {
            callback.invoke(
                newExtractorLink(name, name, streamUrl, ExtractorLinkType.M3U8) {
                    this.referer = mainUrl
                    // planetaryodyssey gate requires Origin on every manifest/segment request.
                    this.headers = mapOf("Origin" to mainUrl)
                }
            )
        } else {
            streamUrl = getSpeedraceStream(tmdbId, isTv, season, episode)
            if (streamUrl != null) {
                callback.invoke(
                    newExtractorLink(name, name, streamUrl, ExtractorLinkType.M3U8) {
                        this.referer = "https://player.videasy.to/"
                        this.headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
                            "Origin" to "https://player.videasy.to"
                        )
                    }
                )
            } else {
                val embedServers = listOf("player.videasy.net", "vidup.to", "vidnest.fun")
                for (server in embedServers) {
                    val embedUrl = buildString {
                        append("https://$server/")
                        append(if (isTv) "tv/$tmdbId/$season/$episode" else "movie/$tmdbId")
                        if (server == "vidup.to") append("?autoPlay=true")
                    }
                    try {
                        if (loadExtractor(embedUrl, mainUrl, subtitleCallback, callback)) break
                    } catch (e: Exception) {
                        Log.w("CinemaBZ", "Embed fallback $server failed: ${e.message}")
                    }
                }
            }
        }

        runCatching {
            val subPath = if (isTv) "tv/$tmdbId/$season/$episode" else "movie/$tmdbId"
            val manifestUrl = "https://rezesubs.com/data/subs/$subPath"
            val subs = JSONObject(app.get(manifestUrl, referer = mainUrl).text).optJSONArray("subtitles")
                ?: return@runCatching
            val seenLangs = HashSet<String>()
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val lang = sub.optString("lang")
                if (lang.isBlank() || !seenLangs.add(lang.lowercase())) continue
                val path = sub.optString("url")
                if (path.isBlank()) continue
                val subUrl = if (path.startsWith("http")) path else "https://rezesubs.com$path"
                subtitleCallback.invoke(newSubtitleFile(lang, subUrl) {
                    this.headers = mapOf("Referer" to mainUrl, "Origin" to mainUrl)
                })
                Log.i("CinemaBZ", "Subtitle: $lang -> $subUrl")
            }
            Log.i("CinemaBZ", "Subtitles: ${seenLangs.size} languages from ${subs.length()} tracks")
        }

        return true
    }
}
