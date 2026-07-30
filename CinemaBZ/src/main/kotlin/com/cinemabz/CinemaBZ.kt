package com.cinemabz

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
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

class CinemaBZ : MainAPI() {
    override var mainUrl = "https://cinema.bz"
    override var name = "CinemaBZ"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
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
        private var tmdbKeyIndex = 0

        private fun nextTmdbKey(): String {
            return TMDB_API_KEYS[(++tmdbKeyIndex) % TMDB_API_KEYS.size]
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

        for (server in listOf("tcloud", "ipcloud")) {
            try {
                val resp = app.get("$mainUrl/api/$server/$path", headers = headers, referer = mainUrl)
                val data = resp.parsedSafe<CinemaStreamResponse>() ?: continue
                val url = data.stream?.url ?: continue
                val decrypted = xorDecrypt(url)
                if (decrypted.isNotEmpty()) return decrypted
            } catch (_: Exception) {}
        }
        return null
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

        val streamUrl = getStreamUrl(tmdbId, mediaType, season, episode)
        if (streamUrl != null) {
            callback.invoke(
                newExtractorLink(name, name, streamUrl, ExtractorLinkType.M3U8) {
                    this.referer = mainUrl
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
                if (loadExtractor(embedUrl, mainUrl, subtitleCallback, callback)) break
            }
        }

        runCatching {
            val subPath = if (isTv) "tv/$tmdbId/$season/$episode" else "movie/$tmdbId"
            for (ext in listOf(".vtt", ".srt")) {
                try {
                    val subUrl = "https://subs.1shows.app/data/subs/$subPath$ext"
                    val resp = app.get(subUrl, referer = mainUrl)
                    if (resp.isSuccessful) {
                        subtitleCallback.invoke(newSubtitleFile("English", subUrl))
                    }
                } catch (_: Exception) {}
            }
        }

        return true
    }
}
