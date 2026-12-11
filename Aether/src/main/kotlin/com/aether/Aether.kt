package com.aether

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URLEncoder

class Aether : MainAPI() {
    override var mainUrl = "https://aether.st"
    override var name = "Aether"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        const val TMDB_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiI1YjEwYWNhZDFhNjY3ZTQwMDEyMGVjMTc1ZDBjZTFmZCIsIm5iZiI6MTcyNDk1Mjg3MC45NDA4NDcsInN1YiI6IjY2ZDBhOTgyODQ1OWYzM2FmMjBmYjdkNSIsInNjb3BlcyI6WyJhcGlfcmVhZCJdLCJ2ZXJzaW9uIjoxfQ.ScGHs1VZTLGpUKWPG7EA-2T29OPcqW_qpJjKL5Yhrjc"
    }

    private val tmdb = "https://api.themoviedb.org/3"
    private val tmdbHeaders = mapOf(
        "Authorization" to "Bearer $TMDB_TOKEN",
        "accept" to "application/json"
    )

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$tmdb/search/multi?query=${URLEncoder.encode(query, "UTF-8")}"
        val body = app.get(url, headers = tmdbHeaders).text
        val arr = JSONObject(body).getJSONArray("results")
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val mt = o.optString("media_type")
            val id = o.optInt("id")
            val title = o.optString("title").ifBlank { o.optString("name") }
            val poster = o.optString("poster_path").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }
            val yearStr = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).take(4)
            val year = yearStr.toIntOrNull()
            when (mt) {
                "movie" -> out.add(newMovieSearchResponse(title, "$mainUrl/movie/$id", TvType.Movie) { this.posterUrl = poster; this.year = year })
                "tv" -> out.add(newTvSeriesSearchResponse(title, "$mainUrl/tv/$id", TvType.TvSeries) { this.posterUrl = poster; this.year = year })
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val (type, id) = parsePath(url)
        if (type == "movie") {
            val o = JSONObject(app.get("$tmdb/movie/$id", headers = tmdbHeaders).text)
            val title = o.optString("title")
            val poster = o.optString("poster_path").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }
            val plot = o.optString("overview")
            val year = o.optString("release_date").take(4).toIntOrNull()
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }
        val show = JSONObject(app.get("$tmdb/tv/$id", headers = tmdbHeaders).text)
        val title = show.optString("name")
        val poster = show.optString("poster_path").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = show.optString("overview")
        val year = show.optString("first_air_date").take(4).toIntOrNull()
        val seasons = show.optJSONArray("seasons") ?: org.json.JSONArray()
        val episodes = mutableListOf<Episode>()
        for (s in 0 until seasons.length()) {
            val sn = seasons.getJSONObject(s).optInt("season_number")
            if (sn <= 0) continue
            runCatching {
                val so = JSONObject(app.get("$tmdb/tv/$id/season/$sn", headers = tmdbHeaders).text)
                val eps = so.optJSONArray("episodes") ?: org.json.JSONArray()
                for (e in 0 until eps.length()) {
                    val eo = eps.getJSONObject(e)
                    val num = eo.optInt("episode_number")
                    val name = eo.optString("name")
                    episodes.add(newEpisode("https://aether.st/tv/$id?s=$sn&e=$num") {
                        this.season = sn
                        this.episode = num
                        this.name = name
                    })
                }
            }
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
        val (type, id, season, episode) = parseData(data)
        val paths = if (type == "tv") {
            listOf("/tv/$id/$season/$episode", "/show/$id/$season/$episode")
        } else {
            listOf("/movie/$id", "/show/$id")
        }
        val hosts = listOf("rock", "gh", "lil", "lul", "meridian")
        val base = "raccoonunbutteredbagel.zip"
        val collected = mutableListOf<Pair<String, String>>()
        for (host in hosts) {
            for (path in paths) {
                val url = "https://$host.$base$path"
                val body = runCatching { app.get(url, referer = "https://aether.st/").text }.getOrNull() ?: continue
                val jo = runCatching { JSONObject(body) }.getOrNull() ?: continue
                if (jo.has("error")) continue
                val u = jo.optString("url").ifBlank { jo.optString("stream") }
                if (u.isNotBlank()) { collected.add(host to u); break }
            }
        }
        // Latino provider on le.aether.cx (host label "lat" -> display "Latino")
        for (path in paths) {
            val url = "https://le.aether.cx$path?lang=lat"
            val body = runCatching { app.get(url, referer = "https://aether.st/").text }.getOrNull() ?: continue
            val jo = runCatching { JSONObject(body) }.getOrNull() ?: continue
            if (jo.has("error")) continue
            val u = jo.optString("url").ifBlank { jo.optString("stream") }
            if (u.isNotBlank()) { collected.add("lat" to u); break }
        }
        if (collected.isEmpty()) return false

        val multi = collected.size > 1
        for ((host, streamUrl) in collected) {
            val display = if (host == "lat") "Latino" else host
            val linkName = if (multi) "Aether ($display)" else "Aether"
            // Origin: https://cinema.army is required by planetaryodyssey.xyz or it 403s.
            callback(newExtractorLink(name, linkName, streamUrl, ExtractorLinkType.M3U8) {
                referer = "https://aether.st/"
                headers = mapOf("Referer" to "https://aether.st/", "Origin" to "https://cinema.army")
            })
        }

        runCatching {
            val subBase = "https://sub.vdrk.site/v1/$type/$id" + if (type == "tv") "/$season/$episode" else ""
            val arr = org.json.JSONArray(app.get(subBase, referer = "https://aether.st/").text)
            var n = 0
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val label = o.optString("label")
                if (!label.contains("English", ignoreCase = true)) continue
                n++
                subtitleCallback(newSubtitleFile("English $n", o.optString("file")))
            }
        }
        return true
    }

    private fun parsePath(url: String): Pair<String, String> {
        val u = url.substringAfter("aether.st/")
        val parts = u.split("/")
        return parts[0] to parts.getOrElse(1) { "" }
    }

    private fun parseData(data: String): Quadruple {
        val u = java.net.URI(data)
        val path = u.path.trim('/')
        val parts = path.split("/")
        val type = parts.getOrElse(0) { "" }
        val id = parts.getOrElse(1) { "" }
        val q = u.query.orEmpty()
        fun qp(k: String) = q.split("&").firstOrNull { it.startsWith("$k=") }?.substringAfter("=")
        val season = qp("s")?.toIntOrNull() ?: 1
        val episode = qp("e")?.toIntOrNull() ?: 1
        return Quadruple(type, id, season, episode)
    }

    private data class Quadruple(val type: String, val id: String, val season: Int, val episode: Int)
}
