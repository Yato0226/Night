package com.reanime

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newSubtitleFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class ReAnime : MainAPI() {
    override var mainUrl = "https://reanime.cz"
    override var name = "ReAnime"
    override var lang = "en"
    override val hasMainPage = false
    override val supportedTypes = setOf(TvType.Anime)

    // ---- helpers ----
    private fun sha256Hex(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun sha256Bytes(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    private fun leb(b: ByteArray, i: IntArray, signed: Boolean = false): Int {
        var r = 0; var s = 0
        while (true) {
            val x = b[i[0]].toInt() and 0xFF; i[0]++
            r = r or ((x and 0x7F) shl s)
            s += 7
            if ((x and 0x80) == 0) {
                if (signed && (x and 0x40) != 0) r -= 1 shl s
                return r
            }
        }
    }

    data class Mod(val types: MutableList<Int>, val ftypes: MutableList<Int>, val bodies: MutableList<ByteArray>, val datas: MutableList<Pair<Int, ByteArray>>)
    private class Br(val n: Int) : Exception()

    private inner class VM(val mod: Mod) {
        val mem = ByteArray(65536)
        val globals = intArrayOf(0)
        init { for ((off, blob) in mod.datas) blob.copyInto(mem, off) }
        val stack = mutableListOf<Int>()

        fun call(fidx: Int, args: List<Int>): Int? {
            val nparams = mod.types[mod.ftypes[fidx]]
            val body = mod.bodies[fidx]
            val idx = intArrayOf(0)
            val nloc = leb(body, idx)
            var nlocal = nparams
            for (k in 0 until nloc) {
                val cnt = leb(body, idx); leb(body, idx); nlocal += cnt
            }
            val expr = parseExpr(body, idx)
            val locals = (args + List(nlocal - args.size) { 0 }).toMutableList()
            stack.clear()
            try { exec(expr, locals) } catch (e: Br) { if (e.n != 0) throw e }
            return if (stack.isNotEmpty()) stack.last() else null
        }

        fun exec(seq: List<*>, locals: MutableList<Int>) {
            for (node in seq) {
                val l = node as List<*>
                when (l[0]) {
                    "push" -> stack.add(l[1] as Int)
                    "lget" -> stack.add(locals[l[1] as Int])
                    "lset" -> locals[l[1] as Int] = stack.removeAt(stack.lastIndex)
                    "ltee" -> locals[l[1] as Int] = stack.last()
                    "gget" -> stack.add(globals[l[1] as Int])
                    "gset" -> globals[l[1] as Int] = stack.removeAt(stack.lastIndex)
                    "load8" -> { val a = stack.removeAt(stack.lastIndex); stack.add(mem[a and 0xFFFF].toInt() and 0xFF) }
                    "store8" -> { val v = stack.removeAt(stack.lastIndex); val a = stack.removeAt(stack.lastIndex); mem[a and 0xFFFF] = (v and 0xFF).toByte() }
                    "op" -> {
                        val b = stack.removeAt(stack.lastIndex); val a = stack.removeAt(stack.lastIndex)
                        stack.add(binop(l[1] as Int, a, b))
                    }
                    "block" -> { try { exec(l[1] as List<*>, locals) } catch (e: Br) { if (e.n != 0) throw Br(e.n - 1) } }
                    "loop" -> { while (true) { try { exec(l[1] as List<*>, locals); break } catch (e: Br) { if (e.n != 0) throw Br(e.n - 1) } } }
                    "if" -> {
                        val c = stack.removeAt(stack.lastIndex)
                        val branch = if (c != 0) l[1] as List<*> else l[2] as List<*>
                        try { exec(branch, locals) } catch (e: Br) { if (e.n != 0) throw Br(e.n - 1) }
                    }
                    "br" -> throw Br(l[1] as Int)
                    "br_if" -> { if (stack.removeAt(stack.lastIndex) != 0) throw Br(l[1] as Int) }
                }
            }
        }

        fun binop(op: Int, a: Int, b: Int): Int = when (op) {
            0x6A -> (a + b)
            0x6B -> (a - b)
            0x6C -> (a * b)
            0x71 -> a and b
            0x72 -> a or b
            0x73 -> a xor b
            0x74 -> (a shl (b and 31))
            0x76 -> (a ushr (b and 31))
            0x75 -> (a shr (b and 31))
            0x4F -> if (a >= b) 1 else 0
            else -> throw IllegalStateException("unsupported opcode 0x%02x".format(op))
        }
    }

    private fun parseModule(raw: ByteArray): Mod {
        val sections = mutableMapOf<Int, ByteArray>()
        var i = 8
        while (i < raw.size) {
            val sid = raw[i].toInt() and 0xFF; i++
            val idx = intArrayOf(i)
            val n = leb(raw, idx); i = idx[0]
            sections[sid] = raw.copyOfRange(i, i + n); i += n
        }
        val mod = Mod(mutableListOf(), mutableListOf(), mutableListOf(), mutableListOf())
        sections[1]?.let { s ->
            val idx = intArrayOf(0)
            val ntypes = leb(s, idx)
            for (k in 0 until ntypes) {
                idx[0]++ // 0x60
                val np = leb(s, idx)
                for (j in 0 until np) idx[0]++ // skip param types (1 byte each)
                val nr = leb(s, idx)
                for (j in 0 until nr) idx[0]++
                mod.types.add(np)
            }
        }
        sections[3]?.let { s ->
            val idx = intArrayOf(0)
            val nfunc = leb(s, idx)
            for (k in 0 until nfunc) {
                mod.ftypes.add(s[idx[0]].toInt() and 0xFF); idx[0]++
            }
        }
        sections[10]?.let { s ->
            val idx = intArrayOf(0)
            val ncode = leb(s, idx)
            for (k in 0 until ncode) {
                val szIdx = intArrayOf(idx[0])
                val sz = leb(s, szIdx); idx[0] = szIdx[0]
                mod.bodies.add(s.copyOfRange(idx[0], idx[0] + sz)); idx[0] += sz
            }
        }
        sections[11]?.let { s ->
            val idx = intArrayOf(0)
            val nd = leb(s, idx)
            for (k in 0 until nd) {
                val flags = leb(s, idx)
                idx[0]++ // 0x41
                val off = leb(s, idx, true)
                idx[0]++ // 0x0b
                val nIdx = intArrayOf(idx[0])
                val n = leb(s, nIdx); idx[0] = nIdx[0]
                mod.datas.add(Pair(off, s.copyOfRange(idx[0], idx[0] + n))); idx[0] += n
            }
        }
        return mod
    }

    private fun parseExpr(b: ByteArray, i: IntArray): MutableList<Any> {
        val out = mutableListOf<Any>()
        while (true) {
            val op = b[i[0]].toInt() and 0xFF; i[0]++
            when (op) {
                0x0B -> return out
                0x02, 0x03 -> {
                    i[0]++ // blocktype
                    val body = parseExpr(b, i)
                    out.add(if (op == 0x02) listOf("block", body) else listOf("loop", body))
                }
                0x04 -> {
                    i[0]++ // blocktype
                    val a = parseExpr(b, i)
                    val b2 = if (i[0] < b.size && (b[i[0]].toInt() and 0xFF) == 0x05) { i[0]++; parseExpr(b, i) } else { i[0]++; mutableListOf<Any>() }
                    out.add(listOf("if", a, b2))
                }
                0x0C, 0x0D -> {
                    val d = leb(b, i)
                    out.add(listOf(if (op == 0x0C) "br" else "br_if", d))
                }
                0x41 -> {
                    val v = leb(b, i, true)
                    out.add(listOf("push", v and 0xFFFFFFFF.toInt()))
                }
                in 0x20..0x24 -> {
                    val v = leb(b, i)
                    val kind = when (op) { 0x20 -> "lget"; 0x21 -> "lset"; 0x22 -> "ltee"; 0x23 -> "gget"; else -> "gset" }
                    out.add(listOf(kind, v))
                }
                0x28, 0x2D -> { leb(b, i); leb(b, i); out.add(listOf("load8")) }
                0x3A -> { leb(b, i); leb(b, i); out.add(listOf("store8")) }
                else -> out.add(listOf("op", op))
            }
        }
    }

    // ---- config derivation ----
    private fun deriveFieldNames(seed: String): Map<String, String> {
        var e = seed
        for (a in 0..2) e = sha256Hex(e + a.toString())
        var r = e
        for (a in 0..2) r = sha256Hex(r + a.toString())
        val m = mutableMapOf<String, String>()
        m["vf"] = "vf_${e.substring(0, 8)}"
        m["kf"] = "kf_${e.substring(8, 16)}"
        m["ivf"] = "ivf_${e.substring(16, 24)}"
        m["cd"] = "cd_${e.substring(24, 32)}"
        m["ad"] = "ad_${e.substring(32, 40)}"
        m["od"] = "od_${e.substring(40, 48)}"
        m["token"] = "${e.substring(48, 64)}_${e.substring(56, 64)}"
        m["keyFrag2"] = "${r.substring(0, 16)}_${r.substring(16, 24)}"
        return m
    }

    private fun lookup(html: String, name: String): String? {
        // accept name:"v" and "name":"v"
        val r1 = Regex("""$name\s*:\s*"([^"]+)"""")
        val r2 = Regex(""""$name"\s*:\s*"([^"]+)"""")
        r1.find(html)?.groupValues?.get(1)?.let { return it }
        r2.find(html)?.groupValues?.get(1)?.let { return it }
        return null
    }

    // pure-ish decrypt chain; returns master URL or null
    fun decryptChain(embedHtml: String, apiJson: String, masterBody: ByteArray? = null): String? {
        val seed = Regex("""obfuscation_seed:"([^"]+)"""").find(embedHtml)?.groupValues?.get(1) ?: return null
        val fields = deriveFieldNames(seed)
        val kf = lookup(embedHtml, fields["kf"]!!) ?: return null
        val ivf = lookup(embedHtml, fields["ivf"]!!) ?: return null
        val tokenRef = lookup(embedHtml, fields["token"]!!) ?: return null
        val keyFrag2Field = fields["keyFrag2"]!!
        val keyFrag2 = lookup(embedHtml, keyFrag2Field) ?: return null
        // wasm payload
        val wPayload = Regex("""w_payload:"([^"]+)"""").find(embedHtml)?.groupValues?.get(1) ?: return null
        val wasmBytes = try { Base64.getDecoder().decode(wPayload) } catch (_: Exception) { return null }
        val mod = parseModule(wasmBytes)
        val vm = VM(mod)
        val frag1 = Base64.getDecoder().decode(kf)
        val frag2 = Base64.getDecoder().decode(keyFrag2)
        val n = frag1.size
        // api keys
        val keyVid = sha256Hex(tokenRef + "vid").substring(0, 10)
        val keyKey = sha256Hex(tokenRef + "key").substring(0, 10)
        // fetch api if apiJson empty? assume provided
        val apiObj = try { JSONObject(apiJson) } catch (_: Exception) { return null }
        val ivB64 = ivf
        val iv = Base64.getDecoder().decode(ivB64)
        val ctB64 = apiObj.optString(keyVid)
        val ct = Base64.getDecoder().decode(ctB64)
        val apiData2 = apiObj.optString(keyKey)
        val in3 = Base64.getDecoder().decode(apiData2)
        // run vm
        val k = 1000; val e = k + n; val m = e + n; val out = m + n
        // write frag1, frag2, in3 (pad mem)
        frag1.copyInto(vm.mem, k)
        frag2.copyInto(vm.mem, e)
        in3.copyInto(vm.mem, m)
        vm.call(0, listOf(java.lang.Long.parseLong(seed.substring(0, 8), 16).toInt()))
        vm.call(1, listOf(k, e, m, out, n))
        val derived = vm.mem.copyOfRange(out, out + n)
        // pbkdf2
        // PBKDF2-HMAC-SHA256(password=derived raw bytes, salt=seed UTF-8, 1000, 32)
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        val salt = seed.toByteArray(Charsets.UTF_8)
        val u1 = ByteArray(32)
        var t = salt + byteArrayOf(0, 0, 0, 1)
        mac.init(javax.crypto.spec.SecretKeySpec(derived, "HmacSHA256"))
        val h = mac.doFinal(t)
        System.arraycopy(h, 0, u1, 0, 32)
        var u = u1.copyOf()
        for (iter in 2..1000) {
            mac.reset()
            val hi = mac.doFinal(u)
            for (j in 0 until 32) u1[j] = (u1[j].toInt() xor hi[j].toInt()).toByte()
            u = hi
        }
        val pbkdf = u1
        for (idx in 0 until 32) pbkdf[idx] = (pbkdf[idx].toInt() xor seed[idx % seed.length].code).toByte()
        val aesKey = sha256Bytes(pbkdf)
        // aes-256-cbc decrypt
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
        val plain = cipher.doFinal(ct)
        val masterUrl = String(plain)
        // stage 2: pk from data section
        val pkRegion = ByteArray(32)
        for (i in 0 until 32) pkRegion[i] = (vm.mem[2000 + i].toInt() xor vm.mem[2032 + i].toInt()).toByte()
        // verify master body decrypts to #EXTM3U if provided
        if (masterBody != null) {
            // base64 decode masterBody? masterBody is already bytes of response; try base64
            val b64 = String(masterBody).trim()
            val dec = try { Base64.getDecoder().decode(b64) } catch (_: Exception) { masterBody }
            val xored = ByteArray(dec.size)
            for (i in dec.indices) xored[i] = (dec[i].toInt() xor pkRegion[i % 32].toInt()).toByte()
            val txt = String(xored)
            if (!txt.startsWith("#EXTM3U")) return null
        }
        return masterUrl
    }

    companion object {
        @Volatile private var server: java.net.ServerSocket? = null
        @Volatile private var port: Int = 0
        private val playlists = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val proxies = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

        @Synchronized
        fun startServer(): Int? {
            val existing = server
            if (existing != null && !existing.isClosed) {
                return port
            }
            return try {
                val s = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
                s.reuseAddress = true
                server = s
                port = s.localPort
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
                                    // read headers until empty line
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
                                        val prox = proxies[path]
                                        if (prox != null) {
                                            val (u, ref) = prox
                                            try {
                                                val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                                                conn.requestMethod = "GET"
                                                conn.setRequestProperty("Referer", ref)
                                                conn.connectTimeout = 15000
                                                conn.readTimeout = 15000
                                                conn.instanceFollowRedirects = true
                                                val code = conn.responseCode
                                                if (code in 200..299) {
                                                    val ct = conn.contentType ?: "application/octet-stream"
                                                    val bytes = conn.inputStream.readBytes()
                                                    out.write("HTTP/1.1 200 OK\r\n".toByteArray())
                                                    out.write("Content-Type: $ct\r\n".toByteArray())
                                                    out.write("Content-Length: ${bytes.size}\r\n".toByteArray())
                                                    out.write("Connection: close\r\n\r\n".toByteArray())
                                                    out.write(bytes)
                                                } else {
                                                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                                }
                                                conn.disconnect()
                                            } catch (_: Exception) {
                                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                            }
                                        } else {
                                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                        }
                                    }
                                    out.flush()
                                } catch (_: Exception) { } finally {
                                    try { c.close() } catch (_: Exception) { }
                                }
                            }.apply { isDaemon = true; start() }
                        } catch (_: Exception) { }
                    }
                }
                t.isDaemon = true
                t.start()
                port
            } catch (e: Exception) {
                Log.e("ReAnime", "loopback server start failed: ${e.message}")
                null
            }
        }

        @Synchronized
        fun register(path: String, text: String) {
            if (port == 0) startServer()
            playlists[path] = text
        }

        @Synchronized
        fun registerProxy(url: String, referer: String): String {
            if (port == 0) startServer()
            val path = "/${java.util.UUID.randomUUID()}/p/${proxies.size}.bin"
            proxies[path] = url to referer
            return path
        }

        fun urlFor(path: String): String = "http://127.0.0.1:$port$path"
    }

    // ---- API ----
    private fun api(path: String) = "$mainUrl$path"

    private suspend fun getText(url: String, referer: String? = null): String? {
        return try {
            val r = app.get(url, referer = referer)
            r.text
        } catch (e: Exception) {
            Log.e("ReAnime", "get $url failed: ${e.message}")
            null
        }
    }

    fun titleText(o: JSONObject): String {
        val to = o.optJSONObject("title")
        if (to != null) {
            for (k in listOf("english", "user_preferred", "romaji", "native")) {
                val v = to.optString(k); if (v.isNotBlank()) return v
            }
        }
        return o.optString("title").ifBlank { o.optString("name") }
    }
    fun posterUrl(o: JSONObject): String {
        val co = o.optJSONObject("cover_image")
        if (co != null) {
            for (k in listOf("extra_large", "large", "medium")) {
                val v = co.optString(k); if (v.isNotBlank()) return v
            }
        }
        return o.optString("cover").ifBlank { o.optString("poster").ifBlank { o.optString("image") } }
    }
    fun parseSearch(txt: String): List<SearchResponse> {
        val arr = try { JSONObject(txt).optJSONArray("results") ?: JSONObject(txt).optJSONArray("data") ?: JSONArray(txt) } catch (_: Exception) { JSONArray() }
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("anime_id").ifBlank { o.optString("id") }
            val title = titleText(o)
            val poster = posterUrl(o)
            if (id.isBlank() || title.isBlank()) continue
            out.add(newAnimeSearchResponse(title, "$mainUrl/anime/$id", TvType.Anime) { posterUrl = poster })
        }
        return out
    }
    override suspend fun search(query: String): List<SearchResponse> {
        val url = api("/api/v1/search?q=${URLEncoder.encode(query, "UTF-8")}&limit=30")
        val txt = getText(url) ?: return emptyList()
        return parseSearch(txt)
    }

    fun parseDetail(txt: String): JSONObject = (try { JSONObject(txt) } catch (_: Exception) { JSONObject() }).let { it.optJSONObject("data") ?: it }
    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast("/")
        val txt = getText(api("/api/v1/anime/$id")) ?: return null
        val o = try { JSONObject(txt) } catch (_: Exception) { return null }
        val data = o.optJSONObject("data") ?: o
        val title = titleText(data)
        val poster = posterUrl(data)
        val desc = data.optString("description").ifBlank { data.optString("synopsis") }
        val year = data.optString("year").ifBlank { data.optString("season_year") }.toIntOrNull()
        val anilist = data.optString("anilist_id").ifBlank { data.optString("anilistId") }
        val genres = data.optJSONArray("genres")
        val genreList = mutableListOf<String>()
        if (genres != null) for (i in 0 until genres.length()) genreList.add(genres.optString(i))
        val epsTxt = getText(api("/api/v1/anime/$id/episodes")) ?: ""
        val epsArr = try { JSONObject(epsTxt).optJSONArray("data") ?: JSONArray(epsTxt) } catch (_: Exception) { JSONArray() }
        val episodes = mutableListOf<Episode>()
        for (i in 0 until epsArr.length()) {
            val e = epsArr.optJSONObject(i) ?: continue
            val num = e.optInt("episode_number", e.optString("episode_number").toIntOrNull() ?: 0)
            val playable = e.optBoolean("playable", true)
            if (!playable) continue
            episodes.add(newEpisode("$url#ep=$num&anilist=$anilist") {
                name = "Episode $num"
                episode = num
            })
        }
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            posterUrl = poster
            plot = desc
            this.year = year
            tags = genreList
        }
    }

    private fun httpGet(url: String, referer: String): String {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.setRequestProperty("Referer", referer)
        c.inputStream.use { return it.readBytes().toString(Charsets.UTF_8) }
    }

    // Pure helper: returns the #EXT-X-MEDIA:TYPE=AUDIO line at the given track index
    // among lines containing URI="...". Falls back to index 0 when out of range.
    private fun pickAudioMediaLine(masterText: String, trackIndex: Int): String? {
        val audioLines = masterText.split("\\n".toRegex()).filter { it.contains("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") && it.contains("URI=\"") }
        if (audioLines.isEmpty()) return null
        val idx = if (trackIndex in audioLines.indices) trackIndex else 0
        return audioLines[idx]
    }

    private var chosenAudioLine: String? = null

    private fun proxyPlaylist(text: String, base: String?, referer: String): String {
        fun resolve(rel: String, baseParent: String): String {
            if (rel.startsWith("http")) return rel
            if (rel.startsWith("../")) return baseParent.substringBeforeLast("/") + "/" + rel.removePrefix("../")
            return if (baseParent.isNotBlank()) "$baseParent/$rel" else rel
        }
        val parent = base ?: ""
        return text.split("\n").joinToString("\n") { line ->
            val t = line.trim()
            if (t.isBlank()) return@joinToString line
            if (t.startsWith("#")) {
                if (t.contains("URI=\"")) {
                    t.replace(Regex("""URI="([^"]+)"""")) { mr ->
                        val u = mr.groupValues[1]
                        val abs = if (u.startsWith("http")) u else resolve(u, parent)
                        if (abs.startsWith("http://127.0.0.1")) "URI=\"$abs\"" else "URI=\"${Companion.urlFor(Companion.registerProxy(abs, referer))}\""
                    }
                } else t
            } else {
                val url = if (t.startsWith("http")) t else resolve(t, parent)
                if (!url.startsWith("http") || url.startsWith("http://127.0.0.1")) url else Companion.urlFor(Companion.registerProxy(url, referer))
            }
        }
    }

    private fun flattenSubPlaylist(embedHtml: String, apiJson: String, pickAudio: Boolean): String? {
        val masterUrl = decryptChain(embedHtml, apiJson) ?: return null
        val seed = Regex("""obfuscation_seed:"([^"]+)"""").find(embedHtml)?.groupValues?.get(1) ?: return null
        val fields = deriveFieldNames(seed)
        val wPayload = Regex("""w_payload:"([^"]+)"""").find(embedHtml)?.groupValues?.get(1) ?: return null
        val wasmBytes = Base64.getDecoder().decode(wPayload)
        val mod = parseModule(wasmBytes)
        val vm = VM(mod)
        val pk = ByteArray(32)
        for (i in 0 until 32) pk[i] = (vm.mem[2000 + i].toInt() xor vm.mem[2032 + i].toInt()).toByte()
        val masterBody = httpGet(masterUrl, "https://flixcloud.cc/")
        val b64 = masterBody.trim()
        val dec = try { Base64.getDecoder().decode(b64) } catch (_: Exception) { masterBody.toByteArray() }
        val xored = ByteArray(dec.size)
        for (i in dec.indices) xored[i] = (dec[i].toInt() xor pk[i % 32].toInt()).toByte()
        val masterText = String(xored)
        if (!masterText.startsWith("#EXTM3U")) return null
        val parent = masterUrl.substringBeforeLast("/")
        fun resolve(rel: String, baseParent: String): String {
            if (rel.startsWith("http")) return rel
            if (rel.startsWith("../")) return baseParent.substringBeforeLast("/") + "/" + rel.removePrefix("../")
            return "$baseParent/$rel"
        }
        val lines = masterText.split("\n")
        // find target sub url
        var targetSubUrl: String? = null
        var i = 0
        if (pickAudio) {
            val defaultIdx = Regex("""default_audio_track:(\d+)""").find(embedHtml)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val chosen = pickAudioMediaLine(masterText, defaultIdx)
            chosenAudioLine = chosen
            if (chosen != null) {
                val uri = Regex("""URI="([^"]+)"""").find(chosen)!!.groupValues[1]
                targetSubUrl = resolve(uri, parent)
            }
        } else {
            // master playlist with #EXT-X-STREAM-INF
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    var j = i + 1
                    while (j < lines.size && lines[j].isBlank()) j++
                    if (j < lines.size) {
                        targetSubUrl = resolve(lines[j].trim(), parent)
                        break
                    }
                }
                i++
            }
            // flat media playlist (v2/v3): no STREAM-INF; treat decrypted text as the video playlist
            if (targetSubUrl == null && masterText.contains("#EXTINF")) {
                val rewritten = masterText.split("\n").joinToString("\n") { line ->
                    val t = line.trim()
                    if (t.isBlank() || t.startsWith("#")) {
                        // rewrite URI="..." in key lines
                        if (t.contains("URI=\"")) {
                            t.replace(Regex("""URI="([^"]+)"""")) { mr ->
                                val u = mr.groupValues[1]
                                "URI=\"" + (if (u.startsWith("http")) u else resolve(u, parent)) + "\""
                            }
                        } else t
                    } else {
                        if (t.startsWith("http")) t else resolve(t, parent)
                    }
                }
                return proxyPlaylist(rewritten, parent, "https://flixcloud.cc/")
            }
        }
        val subUrl = targetSubUrl ?: return null
        val subBody = httpGet(subUrl, "https://flixcloud.cc/")
        val subDec = try { Base64.getDecoder().decode(subBody.trim()) } catch (_: Exception) { subBody.toByteArray() }
        val subXor = ByteArray(subDec.size)
        for (j in subDec.indices) subXor[j] = (subDec[j].toInt() xor pk[j % 32].toInt()).toByte()
        var subText = String(subXor)
        val subParent = subUrl.substringBeforeLast("/")
        subText = subText.replace("URI=\"key.bin\"", "URI=\"$subParent/key.bin\"")
        subText = proxyPlaylist(subText, subParent, "https://flixcloud.cc/")
        if (!subText.startsWith("#EXTM3U")) return null
        return subText
    }

    fun buildMasterPlaylist(embedHtml: String, apiJson: String): String? = flattenSubPlaylist(embedHtml, apiJson, false)
    fun buildAudioPlaylist(embedHtml: String, apiJson: String): String? = flattenSubPlaylist(embedHtml, apiJson, true)
    fun buildMasterDataUri(embedHtml: String, apiJson: String): String? = buildMasterPlaylist(embedHtml, apiJson)
    fun buildAudioDataUri(embedHtml: String, apiJson: String): String? = buildAudioPlaylist(embedHtml, apiJson)

    fun pickDataLink(flixJson: String): String {
        val flixObj = try { JSONObject(flixJson) } catch (_: Exception) { return "" }
        // earlier fallbacks (old response shapes)
        flixObj.optString("dataLink").takeIf { it.isNotBlank() }?.let { return it }
        flixObj.optJSONObject("data")?.optString("dataLink")?.takeIf { it.isNotBlank() }?.let { return it }
        val servers = flixObj.optJSONArray("servers") ?: return ""
        var fallback = ""
        for (i in 0 until servers.length()) {
            val s = servers.optJSONObject(i) ?: continue
            val link = s.optString("dataLink")
            if (link.isBlank()) continue
            if (fallback.isBlank()) fallback = link
            val hardsub = s.optBoolean("hardsub", false)
            val dataType = s.optString("dataType")
            if (dataType == "sub" && !hardsub) return link
        }
        return fallback
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val epNum = Regex("""#ep=(\d+)""").find(data)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val anilist = Regex("""anilist=([^&#]+)""").find(data)?.groupValues?.get(1) ?: ""
        val urlBase = data.substringBefore("#")
        val animeId = urlBase.substringAfterLast("/")
        var ail = anilist
        if (ail.isBlank()) {
            val t = getText(api("/api/v1/anime/$animeId"))
            val o = try { JSONObject(t ?: "") } catch (_: Exception) { null }
            val d = o?.optJSONObject("data") ?: o
            ail = d?.optString("anilist_id") ?: ""
        }
        val flixUrl = api("/api/flix/$ail/$epNum")
        val flixTxt = getText(flixUrl) ?: return false
        val flixObj = try { JSONObject(flixTxt) } catch (_: Exception) { return false }

        // Build source list from servers where dataType=="sub"; hardsub rows use serverName as-is.
        val sources = mutableListOf<Pair<String, String>>()
        val servers = flixObj.optJSONArray("servers")
        if (servers != null) {
            for (i in 0 until servers.length()) {
                val s = servers.optJSONObject(i) ?: continue
                val dataType = s.optString("dataType")
                if (dataType != "sub") continue
                val link = s.optString("dataLink")
                if (link.isBlank()) continue
                val serverName = s.optString("serverName")
                val hardsub = s.optBoolean("hardsub", false)
                val name = if (hardsub) serverName else "$serverName SUB"
                if (name.isBlank()) continue
                sources.add(name to link)
            }
        }
        if (sources.isEmpty()) return false

        startServer() ?: return false

        var subsEmitted = false
        var emitted = false
        for ((sourceName, dataLink) in sources) {
            try {
                val embed = getText(dataLink, "https://reanime.cz/") ?: continue
                val seed = Regex("""obfuscation_seed:"([^"]+)"""").find(embed)?.groupValues?.get(1) ?: continue
                val fields = deriveFieldNames(seed)
                val tokenField = fields["token"]!!
                val tokenRef = lookup(embed, tokenField) ?: continue

                // subtitles once, from first successful embed
                if (!subsEmitted) {
                    val subStart = embed.indexOf("subtitles:")
                    val subArr = if (subStart >= 0) embed.substring(subStart) else ""
                    val entryRegex = Regex("""\{[^}]*url:"([^"]+)"[^}]*language:"([^"]*)"[^}]*\}""")
                    val entries = entryRegex.findAll(subArr).map { it.groupValues[1] to it.groupValues[2] }
                        .filter { it.first.isNotBlank() && it.second.contains("English", ignoreCase = true) }
                        .toList()
                    val (srt, other) = entries.partition { it.first.substringBefore('?').endsWith(".srt", ignoreCase = true) }
                    var n = 0
                    for ((url, _) in srt + other) {
                        n++
                        val proxied = Companion.urlFor(Companion.registerProxy(url, "https://flixcloud.cc/"))
                        subtitleCallback(newSubtitleFile("English $n", proxied) { this.headers = mapOf("Referer" to "https://flixcloud.cc/") })
                    }
                    subsEmitted = true
                }

                val apiUrl = "https://flixcloud.cc/api/m3u8/$tokenRef"
                val apiJson = getText(apiUrl, "https://flixcloud.cc/") ?: continue
                val audioText = buildAudioPlaylist(embed, apiJson)
                val chosenName = Regex("""NAME="([^"]*)"""").find(chosenAudioLine ?: "")?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "Native"
                val chosenLang = Regex("""LANGUAGE="([^"]*)"""").find(chosenAudioLine ?: "")?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "jpn"
                val videoText = buildMasterPlaylist(embed, apiJson)
                if (videoText == null) {
                    Log.e("ReAnime", "build failed for $sourceName")
                    continue
                }
                val token = java.util.UUID.randomUUID().toString().replace("-", "")
                val vPath = "/$token/video.m3u8"
                val mPath = "/$token/master.m3u8"
                register(vPath, videoText)
                val masterText = if (audioText != null) {
                    val aPath = "/$token/audio.m3u8"
                    register(aPath, audioText)
                    val cn = chosenName
                    val cl = chosenLang
                    "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"$cn\",LANGUAGE=\"$cl\",DEFAULT=YES,AUTOSELECT=YES,URI=\"$aPath\"\n#EXT-X-STREAM-INF:BANDWIDTH=844000,AUDIO=\"aud\"\n$vPath\n"
                } else {
                    "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-STREAM-INF:BANDWIDTH=844000\n$vPath\n"
                }
                register(mPath, masterText)
                val masterUrl = urlFor(mPath)
                callback.invoke(newExtractorLink(sourceName, sourceName, masterUrl, ExtractorLinkType.M3U8) {
                    this.referer = "https://flixcloud.cc/"
                    this.headers = mapOf("Referer" to "https://flixcloud.cc/")
                })
                emitted = true
            } catch (e: Exception) {
                Log.e("ReAnime", "source $sourceName failed: ${e.message}")
            }
        }
        return emitted
    }
}