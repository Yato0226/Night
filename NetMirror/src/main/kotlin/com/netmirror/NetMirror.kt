package com.netmirror

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class NMResponse(
    val results: List<NMResult>?,
    val pager: NMPager?
)

data class NMResult(
    val id: String?,
    val title: String?,
    val backdrop_path: String?,
    @JsonProperty("release_date") val release_date: String?,
    @JsonProperty("media_type") val media_type: String?,
    @JsonProperty("vote_average") val vote_average: String?,
    val cn: String?,
    val info: String?,
    val season: List<NMSeason>?,
    val subjectid: String?,
    val dis: String?,
    val dp: String?,
    val embed: String?,
    @JsonProperty("embed_json") val embed_json: String?,
    @JsonProperty("embed_en") val embed_en: Any?,
    val trailer: String?,
    val genre: List<String>?
)

data class NMSeason(
    val se: Int?,
    val ep: Int?,
    @JsonProperty("allEp") val allEp: String?
)

data class NMPager(
    @JsonProperty("current_page") val current_page: Int?,
    @JsonProperty("items_per_page") val items_per_page: Int?,
    @JsonProperty("total_pages") val total_pages: Int?,
    @JsonProperty("total_results") val total_results: Int?
)

class NetMirror : MainAPI() {
    override var mainUrl = "https://netmirror.center"
    override var name = "NetMirror"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val API_BASE = "https://api2.imdb3.shop/api"
        private const val SEARCH_API = "https://api2.imdb4.shop/api"
        private const val HMAC_SECRET = "net###@@sss"
    }

    private fun hmacSha256(data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        val keySpec = SecretKeySpec(HMAC_SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256")
        mac.init(keySpec)
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun base64UrlEncode(input: String): String {
        return android.util.Base64.encodeToString(
            input.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
    }

    private suspend fun apiGet(url: String): NMResponse? {
        return try {
            app.get(url, headers = mapOf("Content-Type" to "application/json")).parsedSafe()
        } catch (e: Exception) {
            null
        }
    }

    private fun resultToSearchResponse(result: NMResult): SearchResponse? {
        val type = when (result.media_type) {
            "movie" -> TvType.Movie
            "tv" -> TvType.TvSeries
            else -> return null
        }
        val title = result.title?.trim() ?: return null
        val href = "$mainUrl/${result.media_type}/${result.id}"

        return if (type == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = result.backdrop_path
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = result.backdrop_path
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val pages = mutableListOf<HomePageList>()

        val categories = listOf(
            11 to "Trending Movies and TV",
            12 to "Trending in Cinema",
            13 to "Hollywood",
            14 to "Bollywood",
            15 to "South Hindi",
            30 to "Anime",
            31 to "Action Movies",
            32 to "Horror Movies",
            18 to "K-Drama"
        )

        for ((id, title) in categories) {
            val response = apiGet("$API_BASE/tranding?id=$id&page=$page") ?: continue
            val items = response.results?.mapNotNull { result -> resultToSearchResponse(result) } ?: continue

            if (items.isNotEmpty()) {
                pages.add(HomePageList(title, items))
            }
        }

        return if (pages.isNotEmpty()) newHomePageResponse(pages) else null
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = apiGet("$SEARCH_API/search2/${query}?page=1") ?: return emptyList()
        return response.results?.mapNotNull { result -> resultToSearchResponse(result) } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val path = url.removePrefix(mainUrl)
        val response = apiGet("$API_BASE$path") ?: return null
        val result = response.results?.firstOrNull() ?: return null

        val title = result.title?.trim() ?: return null
        val poster = result.backdrop_path
        val year = result.release_date?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() }?.toIntOrNull()
        val plot = result.dis?.trim('"')

        val mediaType = path.split("/").getOrNull(1)

        return if (mediaType == "tv") {
            val episodes = mutableListOf<Episode>()

            if (!result.season.isNullOrEmpty()) {
                for (s in result.season) {
                    val seasonNum = s.se ?: continue
                    val epCount = s.ep ?: continue
                    for (ep in 1..epCount) {
                        episodes.add(
                            newEpisode(url) {
                                name = "S${seasonNum}E$ep"
                                season = seasonNum
                                episode = ep
                            }
                        )
                    }
                }
            }

            if (episodes.isEmpty()) {
                episodes.add(newEpisode(url) {
                    name = title
                    season = 1
                    episode = 1
                })
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val path = data.removePrefix(mainUrl)
        val response = apiGet("$API_BASE$path") ?: return false
        val result = response.results?.firstOrNull() ?: return false

        val subjectid = result.subjectid ?: return false
        val rawTitle = result.title?.trim() ?: ""
        val title = rawTitle.split("[").firstOrNull()?.trim() ?: rawTitle
        val dp = result.dp ?: ""

        val ts = System.currentTimeMillis() / 1000
        val sig = hmacSha256(ts.toString())
        val na = java.net.URLEncoder.encode(base64UrlEncode(title), "UTF-8")

        val servers = listOf(
            "https://speed.watch22.shop",
            "https://play.watch22.shop",
            "https://play.watch21.shop",
            "https://pro2.watch21.shop",
            "https://bet.watch22.shop",
            "https://test.watch21.shop",
            "https://dv.watch22.shop"
        )

        val mediaType = path.split("/").getOrNull(1)
        val isTv = mediaType == "tv"
        val se = if (isTv) "1" else "0"
        val ep = if (isTv) "1" else "0"

        for (server in servers) {
            try {
                val iframeUrl = "$server/play/watchbox.php?id=$subjectid&se=$se&ep=$ep&dp=${java.net.URLEncoder.encode(dp, "UTF-8")}&na=$na&ts=$ts&sig=$sig&exten=true"
                loadExtractor(iframeUrl, mainUrl, subtitleCallback, callback)
            } catch (_: Exception) {}
        }

        return true
    }
}
