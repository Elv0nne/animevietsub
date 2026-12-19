package recloudstream

import android.util.Base64
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import recloudstream.migration.ProviderDomainMigration
import recloudstream.migration.normalizeSiteUrl
import java.io.IOException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private data class PlayerCredsEntry(
    val token: String,
    val pv: String,
    val kw: String,
    val expiresAt: Long
)

private data class CachedPlaylist(
    val url: String,
    val text: String
)

private val playerCreds = ConcurrentHashMap<String, PlayerCredsEntry>()
private const val AVS_CREDS_TTL = 3_300_000L

private val playlistCache = ConcurrentHashMap<String, Pair<CachedPlaylist, Long>>()
private const val AVS_PLAYLIST_TTL = 1_800_000L

private var avsStripLoggedOnce = false

class AnimeVietsubProvider : MainAPI() {
    override var mainUrl = "https://bit.ly/animevietsubtv"
    override var name = "AnimeVietsub"
    override val supportedTypes = setOf(TvType.Anime, TvType.Cartoon, TvType.Movie)
    override var lang = "vi"
    override val hasMainPage = true

    override val mainPage: List<MainPageData> = mainPageOf(
        "/anime-moi/" to "Mới Cập Nhật",
        "/anime-sap-chieu/" to "Sắp Chiếu",
        "/bang-xep-hang/day.html" to "Xem Nhiều Trong Ngày"
    )

    private val avsTokenDeclRegex =
        Regex("""(?:const|var|let)\s+avsToken\s*=\s*((?:"(?:[^"\\]|\\.)*"\s*\+?\s*)+)\s*;""")
    private val avsTokenChunkRegex = Regex(""""((?:[^"\\]|\\.)*)"""")
    private val avsTokenSimpleRegex = Regex("""(?:const|var|let)\s+avsToken\s*=\s*"([^"]+)"""")
    private val avsKwRegex = Regex("""window\._avsKw\s*=\s*"([^"]+)"""")

    companion object {
        private const val CF_CLEAN_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
        private var globalCookies = ""
        private var activeDomain: String? = null
        private const val entryUrl = "https://bit.ly/animevietsubtv"

        private val redirectRegex = Regex("""window\.location\.href\s*=\s*["']([^"']+)["']""")
        private val yearRegex = Regex("""\b(19|20)\d{2}\b""")
        private val durationRegex = Regex("""\d+""")
        private val epNumRegex = Regex("""\d+([.,]\d+)?""")

        private const val AVS_TS_SYNC = 71
        private const val AVS_TS_PACKET = 188
        private const val AVS_TS_SYNC_CHAIN = 8
        private const val AVS_MAX_PREFIX = 4096
        // Exact worst-case bytes needed to verify an 8-packet sync chain up to AVS_MAX_PREFIX:
        // 4096 + (8 - 1) * 188 + 1 = 5413 bytes (~12x smaller than the old 65536-byte clone!).
        private const val AVS_FAST_PROBE_BYTES = (AVS_MAX_PREFIX + (AVS_TS_SYNC_CHAIN - 1) * AVS_TS_PACKET + 1).toLong()

        private val segmentRegex = Regex("""^https?://[^/]*googleusercontent\.com/""", RegexOption.IGNORE_CASE)
        private val midRangeRegex = Regex("""^\s*bytes\s*=\s*0\s*-""")
        private val videoHashRegex = Regex("""/player/([0-9a-f]+)""")
        private val baseUrlRegex = Regex("""^(https?://[^/]+)""")
        private val uriAttrRegex = Regex("""URI="([^"]+)"""")

        @Volatile private var lastAvsPrefix: Int = -1

        private val decryptedPlaylists = object : LinkedHashMap<String, String>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 16
        }
        private val segKeyCache = object : LinkedHashMap<String, ByteArray>(160, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 128
        }
        private val segKeyContext = ConcurrentHashMap<String, Pair<String, String>>()
        private val segKeyFailedAt = ConcurrentHashMap<String, Long>()
        private val playlistLocks = ConcurrentHashMap<String, Mutex>()
        private val segKeyIdRegex = Regex("""/seg-key/([A-Za-z0-9_-]{32,44})(?:[?#]|$)""")
        private val secureRandom = SecureRandom()

        data class PlaylistResult(
            val url: String,
            val text: String,
            val playerUrl: String
        )

        private fun getDecryptedPlaylist(url: String): String? = synchronized(decryptedPlaylists) {
            decryptedPlaylists[url]?.let { return@synchronized it }
            val prefix = url.substringBefore("?")
            decryptedPlaylists.entries.firstOrNull { it.key.substringBefore("?") == prefix }?.value
        }

        private fun putDecryptedPlaylist(key: String, value: String) = synchronized(decryptedPlaylists) {
            decryptedPlaylists[key] = value
        }

        private fun getSegKey(keyUrl: String): ByteArray? = synchronized(segKeyCache) { segKeyCache[keyUrl] }

        private fun containsSegKey(keyUrl: String): Boolean = synchronized(segKeyCache) { segKeyCache.containsKey(keyUrl) }

        private fun putSegKey(keyUrl: String, bytes: ByteArray) = synchronized(segKeyCache) {
            segKeyCache[keyUrl] = bytes
        }

        private fun mergeCookies(existing: String, newCookies: List<String>): String {
            val cookieMap = linkedMapOf<String, String>()
            existing.split(";").forEach { item ->
                val parts = item.split("=", limit = 2)
                if (parts.size == 2) {
                    cookieMap[parts[0].trim()] = parts[1].trim()
                }
            }
            newCookies.forEach { item ->
                val clean = item.substringBefore(";")
                val parts = clean.split("=", limit = 2)
                if (parts.size == 2) {
                    cookieMap[parts[0].trim()] = parts[1].trim()
                }
            }
            return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }
    }

    data class ServerData(
        val groupName: String,
        val hash: String,
        val id: String,
        val href: String
    )

    data class InfoMeta(
        val genres: List<String>,
        val year: Int?,
        val rating: Float?,
        val duration: Int?,
        val status: ShowStatus?,
        val country: String
    )

    private fun getBypassHeaders(referer: String? = null): Map<String, String> {
        val headers = mutableMapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "vi,en-US;q=0.9,en;q=0.8",
            "Upgrade-Insecure-Requests" to "1",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        )
        if (referer != null) {
            headers["Referer"] = referer
        }
        if (globalCookies.isNotEmpty()) {
            headers["Cookie"] = globalCookies
        }
        return headers
    }

    private suspend fun fetchWithBypass(initialUrl: String, referer: String? = null): Document {
        val headers = getBypassHeaders(referer).toMutableMap()
        val response = app.get(initialUrl, headers = headers)
        var html = response.text
        var currentUrl = initialUrl

        val initialCookies = response.okhttpResponse.headers("Set-Cookie")
        if (initialCookies.isNotEmpty()) {
            globalCookies = mergeCookies(globalCookies, initialCookies)
            headers["Cookie"] = globalCookies
        }

        var attempts = 0
        while (html.contains("window.location.href") && attempts < 3) {
            attempts++
            val redirectTarget = redirectRegex.find(html)?.groupValues?.getOrNull(1) ?: break
            currentUrl = if (redirectTarget.startsWith("http")) {
                redirectTarget
            } else {
                URL(URL(currentUrl), redirectTarget).toString()
            }
            delay(300L)
            val nextResp = app.get(currentUrl, headers = headers)
            html = nextResp.text
            val newCookies = nextResp.okhttpResponse.headers("Set-Cookie")
            if (newCookies.isNotEmpty()) {
                globalCookies = mergeCookies(globalCookies, newCookies)
                headers["Cookie"] = globalCookies
            }
        }
        return Jsoup.parse(html)
    }

    private suspend fun getBaseUrl(): String {
        activeDomain?.let { return it }
        try {
            val response = app.get(
                entryUrl,
                headers = getBypassHeaders(),
                allowRedirects = true,
                timeout = 10_000L
            )
            val finalUrl = response.url
            if (finalUrl.startsWith("http") && !finalUrl.contains("bit.ly")) {
                val u = URL(finalUrl)
                val resolved = "${u.protocol}://${u.host}"
                activeDomain = resolved
                return resolved
            }
        } catch (_: Exception) {
        }
        return "https://animevietsub.site".also { activeDomain = it }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val baseUrl = getBaseUrl()
        ProviderDomainMigration.migrate(this, baseUrl)

        val url = if (page == 1 || request.data.contains("bang-xep-hang")) {
            "$baseUrl${request.data}"
        } else {
            "$baseUrl${request.data.removeSuffix("/")}/trang-$page.html"
        }

        val document = fetchWithBypass(url, baseUrl)
        val home = document.select("ul.bxh-movie-phimletv li.group, ul.MovieList li.TPostMv")
            .mapNotNull { element ->
                if (element.hasClass("group")) {
                    val titleEl = element.selectFirst("h3.title-item a") ?: return@mapNotNull null
                    val title = titleEl.text().trim()
                    val href = fixUrl(titleEl.attr("href"), baseUrl) ?: return@mapNotNull null
                    val rawPoster = element.selectFirst("a.thumb img")?.attr("src")
                        ?: element.selectFirst("img")?.attr("data-src")
                    val posterUrl = fixUrl(rawPoster, baseUrl)
                    newMovieSearchResponse(title, href, TvType.Anime) {
                        this.posterUrl = posterUrl
                    }
                } else {
                    toSearchResponse(element, this, baseUrl)
                }
            }

        val hasNext = !request.data.contains("bang-xep-hang") &&
            document.selectFirst("div.wp-pagenavi a.next, div.wp-pagenavi span.current + a") != null

        return newHomePageResponse(HomePageList(request.name, home), hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val baseUrl = getBaseUrl()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val suggestResults = runCatching { searchViaSuggest(baseUrl, trimmed) }
            .getOrDefault(emptyList())
        if (suggestResults.isNotEmpty()) return suggestResults

        return try {
            val tokens = trimmed.lowercase(Locale.ROOT)
                .split(Regex("[^a-z0-9]+"))
                .filter { it.length > 1 }
            val url = "$baseUrl/tim-kiem/${encodeUri(query)}/"
            val doc = fetchWithBypass(url, baseUrl)
            doc.select("ul.MovieList li.TPostMv")
                .mapNotNull { toSearchResponse(it, this, baseUrl) }
                .filter { resp ->
                    if (tokens.isEmpty()) true
                    else {
                        val hay = "${resp.name.lowercase(Locale.ROOT)} ${resp.url.lowercase(Locale.ROOT)}"
                        hay.containsAny(tokens)
                    }
                }
        } catch (_: Exception) {
            suggestResults
        }
    }

    private fun String.containsAny(tokens: List<String>): Boolean = tokens.any { this.contains(it) }

    private suspend fun searchViaSuggest(baseUrl: String, query: String): List<SearchResponse> {
        val headers = getBypassHeaders(baseUrl).toMutableMap().apply {
            put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            put("X-Requested-With", "XMLHttpRequest")
            put("Accept", "*/*")
            put("Origin", baseUrl)
        }
        val body = mapOf("ajaxSearch" to "1", "keysearch" to query)
        val html = app.post("$baseUrl/ajax/suggest", headers = headers, data = body).text
        val doc = Jsoup.parse(html)

        return doc.select("li").mapNotNull { li ->
            if (li.hasClass("ss-bottom")) return@mapNotNull null
            val thumb = li.selectFirst("a.thumb") ?: return@mapNotNull null
            val href = fixUrl(thumb.attr("href"), baseUrl) ?: return@mapNotNull null
            val title = li.selectFirst(".ss-title")?.text()?.trim() ?: return@mapNotNull null
            val poster = parseStyleBackground(thumb.attr("style"))?.let { fixUrl(it, baseUrl) }
            val statusText = li.selectFirst(".ss-info p")?.text()?.trim() ?: ""
            val isSeries = statusText.contains("TẬP", ignoreCase = true) ||
                statusText.contains("VietSub", ignoreCase = true)
            newAnimeSearchResponse(
                title,
                href,
                if (isSeries) TvType.Anime else TvType.AnimeMovie
            ) {
                this.posterUrl = poster
                val epCount = Regex("""(\d+)""").find(statusText)?.value?.toIntOrNull()
                addDubStatus(DubStatus.Subbed, epCount)
            }
        }.distinctBy { it.url }
    }

    private fun parseStyleBackground(style: String): String? =
        Regex("""url\s*\(\s*['"]?([^'")]+)['"]?\s*\)""").find(style)?.groupValues?.getOrNull(1)

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val baseUrl = getBaseUrl()
            val rawReal = normalizeSiteUrl(url, baseUrl)
            val realUrl = rawReal.removeSuffix("/xem-phim.html")
            val watchPageUrl = if (realUrl.contains("xem-phim.html")) {
                realUrl
            } else {
                "${realUrl.removeSuffix("/")}/xem-phim.html"
            }

            val (infoDoc, watchDoc) = coroutineScope {
                val infoDeferred = async {
                    runCatching { fetchWithBypass(realUrl, baseUrl) }.getOrNull()
                }
                val watchDeferred = async {
                    runCatching { fetchWithBypass(watchPageUrl, baseUrl) }.getOrNull()
                }
                infoDeferred.await() to watchDeferred.await()
            }

            val docToExtractInfo = infoDoc ?: watchDoc ?: return null
            val (genres, year, rating, duration, status, country) = extractInfoMeta(docToExtractInfo)
            val isUpcoming = genres.any { it.equals("Anime sắp chiếu", ignoreCase = true) }

            toLoadResponse(
                doc = docToExtractInfo,
                provider = this,
                infoUrl = realUrl,
                baseUrl = baseUrl,
                watchPageDoc = watchDoc ?: infoDoc,
                genres = genres,
                year = year,
                rating = rating,
                duration = duration,
                status = status,
                country = country,
                isUpcoming = isUpcoming,
                incomingUrl = url
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun b64UrlDecode(str: String): ByteArray {
        var s = str.replace('-', '+').replace('_', '/')
        while (s.length % 4 != 0) s += '='
        return Base64.decode(s, Base64.DEFAULT)
    }

    private fun lcgNext(state: Int): Int =
        ((state * 1664525) + 1013904223) and 0xFFFFFFFF.toInt()

    private fun deriveSeed(sk: String): Int {
        val hexPrefix = sk.substring(0, minOf(AVS_TS_SYNC_CHAIN, sk.length))
            .takeWhile { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return if (hexPrefix.isNotEmpty()) hexPrefix.toLong(16).toInt() else 0
    }

    private fun stringUnshuffle(str: String, seed: String): String {
        val chars = str.toCharArray()
        val len = chars.size
        var state = deriveSeed(seed)
        val swaps = mutableListOf<Pair<Int, Int>>()
        for (i in len - 1 downTo 1) {
            state = lcgNext(state)
            val j = ((state.toLong() and 0xFFFFFFFFL) % (i + 1)).toInt()
            swaps.add(i to j)
        }
        for (k in swaps.size - 1 downTo 0) {
            val (a, b) = swaps[k]
            val tmp = chars[a]
            chars[a] = chars[b]
            chars[b] = tmp
        }
        return String(chars)
    }

    private fun createPrng(seed: String): () -> Long {
        var hash = 2166136261L
        for (ch in seed) {
            hash = (16777619L * ((ch.code.toLong() xor hash) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
        }
        var state = hash.toInt()
        if (state == 0) state = 1
        return {
            state = state xor (state shl 13)
            state = (state.toLong() and 0xFFFFFFFFL).toInt()
            state = state xor (state ushr 17)
            state = (state.toLong() and 0xFFFFFFFFL).toInt()
            state = state xor (state shl 5)
            val result = state.toLong() and 0xFFFFFFFFL
            state = result.toInt()
            result
        }
    }

    private fun descramble(data: ByteArray, permKey: String, permSalt: String): ByteArray {
        val len = data.size
        if (len == 0) return ByteArray(0)
        val rng = createPrng("$permKey|$permSalt")
        val perm = IntArray(len) { it }
        for (i in len - 1 downTo 1) {
            val j = (rng() % (i + 1)).toInt()
            val t = perm[i]
            perm[i] = perm[j]
            perm[j] = t
        }
        val output = ByteArray(len)
        var xorState = 0L
        for (i in 0 until len) {
            if ((i and 3) == 0) xorState = rng()
            output[perm[i]] = (data[i].toInt() xor ((xorState ushr ((i and 3) * 8)) and 0xFF).toInt()).toByte()
        }
        return output
    }

    private fun parseEnvelope(envB64: String): JSONObject? {
        return try {
            val bytes = b64UrlDecode(envB64)
            if (bytes.size < 11) return null
            val hasMagic = bytes[0] == 85.toByte() &&
                bytes[1] == 83.toByte() &&
                bytes[2] == 68.toByte() &&
                bytes[3] == 75.toByte()

            if (hasMagic) {
                val start = bytes.indexOfFirst { it == 123.toByte() }
                val end = bytes.indexOfLast { it == 125.toByte() }
                if (start >= 0 && end > start) {
                    val raw = String(bytes.copyOfRange(start, end + 1), Charsets.ISO_8859_1)
                    val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                    runCatching { JSONObject(decoded) }.getOrNull()?.let { return it }
                }
            }

            if (bytes.size < 7) return null
            val payloadLen = ((bytes[5].toInt() and 0xFF) shl 8) or (bytes[6].toInt() and 0xFF)
            if (bytes.size < payloadLen + 7 + 4) return null
            val payload = bytes.copyOfRange(7, payloadLen + 7)
            val decoded = URLDecoder.decode(String(payload, Charsets.ISO_8859_1), "UTF-8")
            JSONObject(decoded)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractAvsToken(html: String): String? {
        val decl = avsTokenDeclRegex.find(html)?.groupValues?.getOrNull(1)
        if (decl != null) {
            val joined = avsTokenChunkRegex.findAll(decl).joinToString("") { it.groupValues[1] }
            if (joined.isNotBlank()) return joined
        }
        return avsTokenSimpleRegex.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun extractAvsKw(html: String): String =
        avsKwRegex.find(html)?.groupValues?.getOrNull(1) ?: ""

    private fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg)
    }

    private fun nativePlayerHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to CF_CLEAN_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8",
        "Referer" to if (referer.endsWith("/")) referer else "$referer/",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "cross-site"
    )

    private fun cdnApiHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", CF_CLEAN_UA)
        put("Accept", "*/*")
        put("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
        if (!referer.isNullOrBlank()) put("Referer", referer)
        put("Sec-Fetch-Dest", "empty")
        put("Sec-Fetch-Mode", "cors")
        put("Sec-Fetch-Site", "same-origin")
    }

    private suspend fun fetchPlayerCredsNative(playerUrl: String, referer: String): PlayerCredsEntry? {
        val response = runCatching {
            app.get(playerUrl, headers = nativePlayerHeaders(referer), timeout = 10L)
        }.getOrNull() ?: return null

        if (response.code != 200) {
            println("AVS: player page HTTP ${response.code}")
            return null
        }

        val html = response.text
        val rawToken = extractAvsToken(html)
        if (rawToken.isNullOrBlank()) {
            println("AVS: player page không có avsToken (len=${html.length})")
            return null
        }

        val computed = AvsPv.computeWithToken(html, rawToken)
        if (computed == null) {
            println("AVS: player page không tính được pv native")
            return null
        }

        val (pv, patchedToken) = computed
        val kw = extractAvsKw(html)
        return PlayerCredsEntry(patchedToken, pv, kw, System.currentTimeMillis() + AVS_CREDS_TTL)
    }

    private fun signAndFetchSegKeySync(keyUrl: String, playerUrl: String, kw: String): ByteArray? {
        val keyId = segKeyIdRegex.find(keyUrl)?.groupValues?.getOrNull(1)
        val reqBuilder = Request.Builder()
            .url(keyUrl)
            .header("User-Agent", CF_CLEAN_UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
            .header("Referer", playerUrl)
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "cors")
            .header("Accept-Encoding", "identity")
            .header("Sec-Fetch-Site", "same-origin")

        var nonce: String? = null
        var kwBytes: ByteArray? = null
        if (kw.isNotEmpty() && keyId != null) {
            val rand = ByteArray(16)
            secureRandom.nextBytes(rand)
            val n = Base64.encodeToString(rand, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val kb = kw.toByteArray(Charsets.ISO_8859_1)
            val proof = hmacSha256(kb, "kwh1|$keyId|$n".toByteArray(Charsets.ISO_8859_1)).copyOfRange(0, 12)
            val proofB64 = Base64.encodeToString(proof, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            reqBuilder.header("X-Seg-Proof", "$n.$proofB64")
            nonce = n
            kwBytes = kb
        }

        return runCatching {
            app.baseClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code != 200) {
                    println("AVS: seg-key ${keyId?.take(AVS_TS_SYNC_CHAIN)} HTTP ${resp.code}")
                    return@use null
                }
                val raw = resp.body?.bytes() ?: return@use null
                val out = when {
                    raw.size == 17 && raw[0] == 1.toByte() && nonce != null && kwBytes != null && keyId != null -> {
                        val mask = hmacSha256(kwBytes, "kwm1|$keyId|$nonce".toByteArray(Charsets.ISO_8859_1))
                        ByteArray(16) { i -> (raw[i + 1].toInt() xor mask[i].toInt()).toByte() }
                    }
                    raw.size == 16 -> raw
                    else -> {
                        println("AVS: seg-key ${keyId?.take(AVS_TS_SYNC_CHAIN)} kích thước lạ ${raw.size}b")
                        null
                    }
                }
                if (out != null) putSegKey(keyUrl, out)
                out
            }
        }.getOrNull()
    }

    private suspend fun prefetchSegKeys(decryptedM3u8: String, playerUrl: String, kw: String) {
        val wanted = uriAttrRegex
            .findAll(decryptedM3u8)
            .map { it.groupValues[1] }
            .filter { it.contains("/seg-key/") && !containsSegKey(it) }
            .distinct()
            .toList()
        if (wanted.isEmpty()) return

        val t0 = System.currentTimeMillis()
        val fetched = coroutineScope {
            wanted.map { ku ->
                async(Dispatchers.IO) {
                    signAndFetchSegKeySync(ku, playerUrl, kw) != null
                }
            }.awaitAll()
        }
        val ok = fetched.count { it }
        println("AVS: prefetch $ok/${wanted.size} khoá song song trong ${System.currentTimeMillis() - t0}ms")
    }

    private suspend fun decryptGoogleApisCdn(playerUrl: String, siteReferer: String): PlaylistResult? {
        val vh = videoHashRegex.find(playerUrl)?.groupValues?.getOrNull(1)
        if (vh != null) {
            val cached = playlistCache[vh]
            if (cached != null && cached.second > System.currentTimeMillis()) {
                println("AVS: playlist cache hit ${vh.take(AVS_TS_SYNC_CHAIN)}")
                return PlaylistResult(cached.first.url, cached.first.text, playerUrl)
            } else if (cached != null) {
                playlistCache.remove(vh)
            }
            val mutex = playlistLocks[vh] ?: Mutex().let { playlistLocks.putIfAbsent(vh, it) ?: it }
            return try {
                mutex.withLock {
                    val cachedLocked = playlistCache[vh]
                    if (cachedLocked != null && cachedLocked.second > System.currentTimeMillis()) {
                        return@withLock PlaylistResult(cachedLocked.first.url, cachedLocked.first.text, playerUrl)
                    }
                    val res = decryptGoogleApisCdnUncached(playerUrl, siteReferer)
                    if (res != null) {
                        playlistCache[vh] = CachedPlaylist(res.url, res.text) to (System.currentTimeMillis() + AVS_PLAYLIST_TTL)
                    }
                    res
                }
            } finally {
                playlistLocks.remove(vh, mutex)
            }
        }
        return decryptGoogleApisCdnUncached(playerUrl, siteReferer)
    }

    private fun buildPlaylistUrl(
        baseUrl: String,
        videoHash: String,
        fcParam: String,
        token: String,
        pv: String
    ): String {
        return "$baseUrl/playlist/$videoHash/playlist.m3u8?token=${URLEncoder.encode(token, "UTF-8")}&fc=$fcParam&pv=${URLEncoder.encode(pv, "UTF-8")}"
    }

    private suspend fun decryptGoogleApisCdnUncached(playerUrl: String, siteReferer: String): PlaylistResult? {
        val videoHash = videoHashRegex.find(playerUrl)?.groupValues?.getOrNull(1) ?: return null
        val baseUrl = baseUrlRegex.find(playerUrl)?.groupValues?.getOrNull(1) ?: return null
        val host = runCatching { URL(playerUrl).host.lowercase(Locale.ROOT) }.getOrNull() ?: return null

        val fcParam = URLEncoder.encode(
            Base64.encodeToString(
                baseUrl.removePrefix("https://").removePrefix("http://").toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            ),
            "UTF-8"
        )

        val cachedCreds = playerCreds[videoHash]
        if (cachedCreds != null) {
            if (cachedCreds.expiresAt > System.currentTimeMillis()) {
                val plUrl = buildPlaylistUrl(baseUrl, videoHash, fcParam, cachedCreds.token, cachedCreds.pv)
                val body = runCatching { fetchDecryptPlaylist(plUrl, cachedCreds.token, playerUrl) }.getOrNull()
                if (!body.isNullOrBlank()) {
                    segKeyContext[host] = playerUrl to cachedCreds.kw
                    prefetchSegKeys(body, playerUrl, cachedCreds.kw)
                    println("AVS: dùng token cache cho ${videoHash.take(AVS_TS_SYNC_CHAIN)} (pv=${cachedCreds.pv})")
                    return PlaylistResult(plUrl, body, playerUrl)
                }
            } else {
                playerCreds.remove(videoHash)
            }
        }

        val creds = fetchPlayerCredsNative(playerUrl, siteReferer) ?: return null
        playerCreds[videoHash] = creds
        segKeyContext[host] = playerUrl to creds.kw
        val plUrl = buildPlaylistUrl(baseUrl, videoHash, fcParam, creds.token, creds.pv)

        for (attempt in 1..2) {
            try {
                val body = fetchDecryptPlaylist(plUrl, creds.token, playerUrl)
                if (!body.isNullOrBlank()) {
                    prefetchSegKeys(body, playerUrl, creds.kw)
                    return PlaylistResult(plUrl, body, playerUrl)
                }
            } catch (e: Exception) {
                println("AVS: playlist lần $attempt lỗi: ${e.message}")
            }
            if (attempt < 2) delay(300L)
        }
        return null
    }

    private suspend fun fetchDecryptPlaylist(
        playlistUrl: String,
        avsToken: String,
        referer: String? = null
    ): String? {
        val m3u8Response = app.get(playlistUrl, headers = cdnApiHeaders(referer))
        val m3u8Text = m3u8Response.text
        println(
            "AVS: playlist HTTP ${m3u8Response.code}, ${m3u8Text.length} bytes" +
                if (m3u8Response.code == 200) ": ${m3u8Text.take(90)}" else ""
        )
        val decrypted = processEncryptedM3u8(m3u8Text, m3u8Response.okhttpResponse.headers, avsToken)
        if (!decrypted.isNullOrBlank()) {
            val segmentCount = decrypted.split("\n").count { it.trim().startsWith("http") }
            println("AVS: decrypt OK, $segmentCount segments")
        } else {
            println("AVS: decrypt FAILED")
        }
        return decrypted
    }

    private fun processEncryptedM3u8(m3u8Text: String, headers: Headers, avsToken: String): String? {
        val plainSegments = m3u8Text.lineSequence().count { it.trim().startsWith("http") }
        if (m3u8Text.trimStart().startsWith("#EXTM3U") && plainSegments > 0) {
            val chunkStyle = m3u8Text.contains("/chunks/")
            val hasTickets = Regex("""[?&]_t=([^&\s]+)""").containsMatchIn(m3u8Text)
            if (!chunkStyle || !hasTickets) {
                println("AVS: playlist đã là m3u8 thật ($plainSegments segment) — dùng thẳng")
                return m3u8Text
            }
            println("AVS: playlist /chunks/ ($plainSegments segment, có _t) → ghép _t để giải mã playlist thật")
        }

        val jwtParts = avsToken.split(".")
        if (jwtParts.size < 2) return null
        var payloadRaw = jwtParts[1].replace('-', '+').replace('_', '/')
        while (payloadRaw.length % 4 != 0) payloadRaw += '='
        val payloadJson = String(Base64.decode(payloadRaw, Base64.DEFAULT), Charsets.UTF_8)
        val jti = JSONObject(payloadJson).optString("jti", "")
        if (jti.isEmpty()) return null
        val jtiOdd = buildString {
            for (i in jti.indices) {
                if (i % 2 == 1) append(jti[i])
            }
        }

        val envHeader = headers["x-envelope"]
            ?: headers["x-avs-envelope"]
            ?: headers["x-stream-envelope"]
            ?: ""

        var cn = ""
        var sk = ""
        var ts = "0"
        var uid = "anon"
        if (envHeader.isNotEmpty()) {
            val envJson = parseEnvelope(envHeader)
            if (envJson != null) {
                cn = envJson.optString("cn", "")
                sk = envJson.optString("sk", "")
                ts = envJson.optString("ts", "0")
                uid = envJson.optString("uid", "anon")
            }
        }
        if (cn.isEmpty()) cn = headers["x-edge-tag"] ?: ""
        if (sk.isEmpty()) sk = headers["x-cache-node"] ?: ""
        if (ts == "0") ts = headers["x-request-trace"] ?: "0"
        if (uid == "anon") {
            headers["x-proxy-digest"]?.let { pd ->
                uid = runCatching { URLDecoder.decode(pd, "UTF-8") }.getOrDefault(uid)
            }
        }
        if (cn.isEmpty() || sk.isEmpty()) return null

        val lines = m3u8Text.split("\n")
        val tValues = mutableListOf<String>()
        val headerLines = mutableListOf<String>()
        val ticketRe = Regex("""[?&]_t=([^&\s]+)""")
        for (line in lines) {
            if (line.startsWith("#") || line.isBlank()) {
                if (!line.startsWith("#EXTINF:") &&
                    !line.startsWith("#EXT-X-ENDLIST") &&
                    !line.startsWith("#EXT-X-KEY")
                ) {
                    headerLines.add(line)
                }
            } else {
                ticketRe.find(line)?.groupValues?.getOrNull(1)?.let { tValues.add(it) }
            }
        }
        if (tValues.isEmpty()) return null

        val concatenated = tValues.joinToString("")
        val looksB64 = cn.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        val cnBytes = if (looksB64) {
            runCatching { b64UrlDecode(cn) }.getOrNull() ?: cn.toByteArray(Charsets.ISO_8859_1)
        } else {
            cn.toByteArray(Charsets.ISO_8859_1)
        }
        if (cnBytes.isEmpty()) return null

        val ivCandidates = linkedSetOf<ByteArray>()
        if (cnBytes.size >= 12) {
            ivCandidates.add(cnBytes.copyOfRange(0, 12))
        } else {
            ivCandidates.add(cnBytes.copyOfRange(0, minOf(12, cnBytes.size)))
        }
        if (cnBytes.size > 12) {
            ivCandidates.add(cnBytes.copyOfRange(cnBytes.size - 12, cnBytes.size))
        }
        runCatching {
            val uidBytes = uid.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            if (uidBytes.size >= 12) ivCandidates.add(uidBytes.copyOfRange(0, 12))
        }

        val unshuffleMethods: List<(String) -> String> = listOf(
            { s -> stringUnshuffle(s, sk) },
            { s -> s }
        )
        val hmacFormats = listOf(
            "$uid:$ts:$sk:0",
            "$uid:$ts:$sk"
        )

        val encUrlRe = Regex("""/hls/[0-9a-f]{24}\.ts\?e=""")
        for (unshuffleFn in unshuffleMethods) {
            for (hmacData in hmacFormats) {
                for (iv in ivCandidates) {
                    try {
                        val unshuffled = unshuffleFn(concatenated)
                        val encryptedBlob = b64UrlDecode(unshuffled)
                        val mac = Mac.getInstance("HmacSHA256")
                        mac.init(SecretKeySpec(cnBytes, "HmacSHA256"))
                        val gcmKeyBytes = mac.doFinal(hmacData.toByteArray(Charsets.UTF_8))

                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(
                            Cipher.DECRYPT_MODE,
                            SecretKeySpec(gcmKeyBytes, "AES"),
                            GCMParameterSpec(128, iv)
                        )
                        val rawResult = cipher.doFinal(encryptedBlob)
                        var m3u8Body = String(rawResult, Charsets.UTF_8)
                        if (!m3u8Body.contains("#EXTINF") && !m3u8Body.contains("/hls/")) {
                            m3u8Body = String(descramble(rawResult, sk, ts), Charsets.UTF_8)
                        }

                        var fullM3u8Text = headerLines.joinToString("\n") + "\n" + m3u8Body
                        if (!fullM3u8Text.contains("#EXT-X-ENDLIST")) {
                            fullM3u8Text += "\n#EXT-X-ENDLIST"
                        }

                        if (encUrlRe.containsMatchIn(fullM3u8Text)) {
                            println("AVS: playlist thật giải mã OK (${hmacData.length}b hmac, iv=${iv.size}) → đổi URL segment")
                            return decryptM3u8SegmentUrls(fullM3u8Text, headerLines, jtiOdd)
                        }
                        if (m3u8Body.contains("#EXTINF")) {
                            println("AVS: playlist thật giải mã OK (${hmacData.length}b hmac, iv=${iv.size})")
                            return fullM3u8Text
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return null
    }

    private fun decryptM3u8SegmentUrls(
        intermediateM3u8: String,
        @Suppress("UNUSED_PARAMETER") headerLines: List<String>,
        jtiOdd: String
    ): String {
        val lines = intermediateM3u8.split("\n")
        val hlsRe = Regex("""/hls/([0-9a-f]{24})\.ts""")
        val outLines = lines.toMutableList()

        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.startsWith("#") || line.isEmpty()) continue
            val m = hlsRe.find(line) ?: continue
            try {
                val fileId = m.groupValues[1]
                val qIdx = line.indexOf('?')
                val params = linkedMapOf<String, String>()
                if (qIdx >= 0) {
                    line.substring(qIdx + 1).split("&").forEach { p ->
                        val eq = p.indexOf('=')
                        if (eq >= 0) {
                            params[p.substring(0, eq)] = p.substring(eq + 1)
                        }
                    }
                }
                val eParam = params["e"] ?: continue
                val iParam = params["i"]?.toIntOrNull() ?: 0

                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(jtiOdd.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                val aesKey = mac.doFinal("url-cipher|$fileId".toByteArray(Charsets.UTF_8))

                val counter = ByteArray(16)
                counter[12] = ((iParam shr 24) and 0xFF).toByte()
                counter[13] = ((iParam shr 16) and 0xFF).toByte()
                counter[14] = ((iParam shr 8) and 0xFF).toByte()
                counter[15] = (iParam and 0xFF).toByte()

                val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(counter))

                var eRaw = eParam.replace('-', '+').replace('_', '/')
                while (eRaw.length % 4 != 0) eRaw += '='
                val decryptedUrl = String(cipher.doFinal(Base64.decode(eRaw, Base64.DEFAULT)), Charsets.UTF_8)
                if (decryptedUrl.startsWith("http")) {
                    outLines[i] = decryptedUrl
                }
            } catch (_: Exception) {
            }
        }

        val encLineRe = Regex("""/hls/[0-9a-f]{24}\.ts""")
        return outLines.filter { l ->
            !l.contains("urn:avs:shield") && !encLineRe.containsMatchIn(l)
        }.joinToString("\n")
    }

    private fun syntheticBytes(request: Request, bytes: ByteArray): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "application/octet-stream")
            .header("Content-Length", bytes.size.toString())
            .body(bytes.toResponseBody("application/octet-stream".toMediaTypeOrNull()))
            .build()
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        return Interceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            val host = request.url.host.lowercase(Locale.ROOT)

            if (host.endsWith("googleapiscdn.com") && request.url.encodedPath.startsWith("/playlist/")) {
                var body = getDecryptedPlaylist(url)

                if (body == null) {
                    body = runCatching {
                        val token = request.url.queryParameter("token") ?: ""
                        if (token.isEmpty()) null
                        else runBlocking {
                            fetchDecryptPlaylist(url, token, extractorLink.referer.takeIf { it.isNotBlank() })
                        }
                    }.getOrNull()?.also { putDecryptedPlaylist(url, it) }
                }

                if (!body.isNullOrBlank()) {
                    println("AVS: interceptor trả playlist đã giải mã (${body.length} bytes)")
                    return@Interceptor Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/vnd.apple.mpegurl")
                        .body(body.toResponseBody("application/vnd.apple.mpegurl".toMediaTypeOrNull()))
                        .build()
                }
                println("AVS: interceptor không có bản giải mã cho $url")
            }

            if ((host == "googleapiscdn.com" || host.endsWith(".googleapiscdn.com")) &&
                request.url.encodedPath.startsWith("/seg-key/")
            ) {
                getSegKey(url)?.let { return@Interceptor syntheticBytes(request, it) }

                val failedAt = segKeyFailedAt[url] ?: 0L
                if (System.currentTimeMillis() - failedAt < 30_000L) {
                    return@Interceptor chain.proceed(request)
                }

                val ctx = segKeyContext[host]
                if (ctx != null) {
                    val kb = signAndFetchSegKeySync(url, ctx.first, ctx.second)
                    if (kb != null && kb.isNotEmpty()) {
                        return@Interceptor syntheticBytes(request, kb)
                    }
                }
                segKeyFailedAt[url] = System.currentTimeMillis()
                return@Interceptor chain.proceed(request)
            }

            if (!segmentRegex.containsMatchIn(url)) {
                return@Interceptor chain.proceed(request)
            }

            val range = request.header("Range")
            val midRange = range != null && !midRangeRegex.containsMatchIn(range)
            if (midRange) return@Interceptor chain.proceed(request)

            val cleanRequest = request.newBuilder()
                .removeHeader("Range")
                .removeHeader("If-Range")
                .header("Accept-Encoding", "identity")
                .build()
            var response = chain.proceed(cleanRequest)
            // Fast single retry on transient CDN edge blips (429/502/503/504).
            if ((response.code == 429 || response.code == 502 || response.code == 503 || response.code == 504) &&
                cleanRequest.method.equals("GET", ignoreCase = true)
            ) {
                response.close()
                try {
                    Thread.sleep(120L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted during AVS segment retry")
                }
                response = chain.proceed(cleanRequest)
            }
            val respBody = response.body ?: return@Interceptor response

            try {
                val originalLength = respBody.contentLength()
                if (originalLength <= 0) return@Interceptor response
                val prefix = findAvsPngPrefixLength(respBody)
                if (prefix > 0 && prefix < originalLength) {
                    val payload = originalLength - prefix
                    val source = respBody.source()
                    val skipped = object : ForwardingSource(source) {
                        private var remaining = prefix
                        private val skipBuf = Buffer()

                        override fun read(sink: Buffer, byteCount: Long): Long {
                            while (remaining > 0) {
                                val n = super.read(skipBuf, minOf(remaining, byteCount))
                                if (n == -1L) return -1L
                                remaining -= n
                                skipBuf.clear()
                            }
                            return super.read(sink, byteCount)
                        }
                    }
                    val newBody = object : ResponseBody() {
                        override fun contentType(): MediaType? = respBody.contentType()
                        override fun contentLength(): Long = payload
                        override fun source(): BufferedSource = skipped.buffer()
                    }
                    if (!avsStripLoggedOnce) {
                        avsStripLoggedOnce = true
                        println("AVS: cắt vỏ PNG $prefix byte / segment $payload byte")
                    }
                    return@Interceptor response.newBuilder()
                        .removeHeader("Content-Range")
                        .removeHeader("Content-Length")
                        .header("Content-Length", payload.toString())
                        .body(newBody)
                        .build()
                }
                response
            } catch (e: Exception) {
                println("AVS: cắt vỏ PNG lỗi: ${e.message}")
                response
            }
        }
    }

    private fun findAvsPngPrefixLength(body: ResponseBody): Long {
        val source = body.source()
        val peeked = source.peek()
        try {
            if (!peeked.request(4L)) return 0L
            val pBuf = peeked.buffer
            // Not a PNG-wrapped segment -> return immediately after checking just 4 bytes!
            if (pBuf[0L] != (-119).toByte() ||
                pBuf[1L] != 80.toByte() ||
                pBuf[2L] != 78.toByte() ||
                pBuf[3L] != AVS_TS_SYNC.toByte()
            ) {
                return 0L
            }

            // O(1) fast-path: verify the last known prefix length first (zero ByteArray allocation).
            val cached = lastAvsPrefix
            if (cached in 1..AVS_MAX_PREFIX) {
                val needed = (cached + (AVS_TS_SYNC_CHAIN - 1) * AVS_TS_PACKET + 1).toLong()
                if (peeked.request(needed)) {
                    var ok = true
                    for (k in 0 until AVS_TS_SYNC_CHAIN) {
                        if (pBuf[(k * AVS_TS_PACKET + cached).toLong()] != AVS_TS_SYNC.toByte()) {
                            ok = false
                            break
                        }
                    }
                    if (ok) return cached.toLong()
                }
            }

            // Fallback scan: probe only AVS_FAST_PROBE_BYTES (5,413B vs old 65,536B!).
            peeked.request(AVS_FAST_PROBE_BYTES)
            val scanLen = minOf(pBuf.size, AVS_FAST_PROBE_BYTES).toInt()
            val head = pBuf.readByteArray(scanLen.toLong())
            var i = 0
            while (i < head.size && i <= AVS_MAX_PREFIX) {
                if (head[i] == AVS_TS_SYNC.toByte()) {
                    var ok = true
                    for (k in 1 until AVS_TS_SYNC_CHAIN) {
                        val idx = k * AVS_TS_PACKET + i
                        if (idx >= head.size || head[idx] != AVS_TS_SYNC.toByte()) {
                            ok = false
                            break
                        }
                    }
                    if (ok) {
                        lastAvsPrefix = i
                        return i.toLong()
                    }
                }
                i++
            }
            return 0L
        } finally {
            peeked.close()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val baseUrl = getBaseUrl()
        val servers = mutableListOf<ServerData>()
        println("AVS: loadLinks data=${data.take(160)}")

        try {
            val jsonArr = JSONArray(data)
            for (i in 0 until jsonArr.length()) {
                val obj = jsonArr.getJSONObject(i)
                servers.add(
                    ServerData(
                        groupName = obj.optString("groupName", "VIP"),
                        hash = obj.optString("hash", ""),
                        id = obj.optString("id", ""),
                        href = obj.optString("href", "")
                    )
                )
            }
        } catch (_: Exception) {
            val realData = normalizeSiteUrl(data, baseUrl)
            try {
                val doc = fetchWithBypass(realData, baseUrl)
                doc.select("a.btn-episode.active, a.episode-link.active, .list-episode a.active")
                    .forEach { el ->
                        val hash = el.attr("data-hash")
                        val id = el.attr("data-id")
                        val groupName = el.closest(".server-group")
                            ?.selectFirst("h3.server-name, h3.server-title, .server-name")
                            ?.text()?.trim() ?: "VIP"
                        if (hash.isNotBlank()) {
                            servers.add(ServerData(groupName, hash, id, realData))
                        }
                    }

                if (servers.isEmpty()) {
                    val watchHref = doc.selectFirst("a[href*=\"xem-phim\"], a.btn-see")
                        ?.attr("href")?.takeIf { it.isNotBlank() }
                    val watchUrl = watchHref?.let { fixUrl(it, baseUrl) }
                    if (watchUrl != null && watchUrl != realData) {
                        val watchDoc = runCatching { fetchWithBypass(watchUrl, baseUrl) }.getOrNull()
                        watchDoc?.select("a.btn-episode, a.episode-link, .list-episode a")
                            ?.forEach { el ->
                                val hash = el.attr("data-hash")
                                val id = el.attr("data-id")
                                val groupName = el.closest(".server-group")
                                    ?.selectFirst("h3.server-name, h3.server-title, .server-name")
                                    ?.text()?.trim() ?: "VIP"
                                if (hash.isNotBlank()) {
                                    servers.add(ServerData(groupName, hash, id, watchUrl))
                                }
                            }
                    }
                }
            } catch (_: Exception) {
                return false
            }
        }

        println("AVS: loadLinks → ${servers.size} server (${servers.map { it.groupName }.distinct()})")
        if (servers.isEmpty()) return false

        coroutineScope {
            servers.map { targetSource ->
                async {
                    try {
                        val postBody = mapOf(
                            "link" to targetSource.hash,
                            "id" to targetSource.id
                        )
                        val ajaxHeaders = getBypassHeaders(baseUrl).toMutableMap().apply {
                            put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                            put("X-Requested-With", "XMLHttpRequest")
                        }
                        val jsonStr = app.post("$baseUrl/ajax/player", headers = ajaxHeaders, data = postBody).text
                        val jsonObj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return@async
                        val link = jsonObj.optString("link")
                        val playTech = jsonObj.optString("playTech")
                        if (link.isNullOrBlank()) return@async

                        if (playTech == "iframe" && link.contains("googleapiscdn.com")) {
                            val tDec = System.currentTimeMillis()
                            val playlist = decryptGoogleApisCdn(link, baseUrl)
                            if (playlist == null) {
                                println("AVS: không lấy được playlist cho ${targetSource.groupName}")
                                return@async
                            }
                            putDecryptedPlaylist(playlist.url, playlist.text)
                            println("AVS: playlist sẵn sàng sau ${System.currentTimeMillis() - tDec}ms (${playlist.text.length} bytes)")
                            val extractorLink = newExtractorLink(
                                "AnimeVietsub",
                                targetSource.groupName,
                                playlist.url,
                                ExtractorLinkType.M3U8
                            ) {
                                this.quality = Qualities.Unknown.value
                                this.referer = playlist.playerUrl
                                this.headers = cdnApiHeaders(playlist.playerUrl)
                            }
                            callback(extractorLink)
                        } else if (link.startsWith("http")) {
                            val type = if (link.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            val extractorLink = newExtractorLink(
                                "AnimeVietsub",
                                targetSource.groupName,
                                link,
                                type
                            ) {
                                this.quality = Qualities.Unknown.value
                            }
                            callback(extractorLink)
                        }
                    } catch (_: Exception) {
                    }
                }
            }.awaitAll()
        }
        return true
    }

    private fun extractInfoMeta(doc: Document): InfoMeta {
        var genres = emptyList<String>()
        var year: Int? = null
        var duration: Int? = null
        var status: ShowStatus? = null
        var country = ""

        for (item in doc.select("ul.InfoList li")) {
            val text = item.text()
            val lowerText = text.lowercase(Locale.ROOT)
            when {
                lowerText.contains("thể loại:") -> {
                    genres = item.select("a").mapNotNull { it.text()?.trim() }
                }
                lowerText.contains("năm:") || lowerText.contains("season:") -> {
                    year = yearRegex.find(text)?.value?.toIntOrNull()
                }
                lowerText.contains("thời lượng:") -> {
                    duration = durationRegex.find(text)?.value?.toIntOrNull()
                }
                lowerText.contains("trạng thái:") -> {
                    status = when {
                        lowerText.contains("đang chiếu") || lowerText.contains("cập nhật") -> ShowStatus.Ongoing
                        lowerText.contains("hoàn thành") || lowerText.contains("full") -> ShowStatus.Completed
                        else -> null
                    }
                }
                lowerText.contains("quốc gia:") -> {
                    country = item.select("a").text().lowercase(Locale.ROOT)
                }
            }
        }
        val rating = doc.selectFirst("div#star")?.attr("data-score")?.toFloatOrNull()
        return InfoMeta(genres, year, rating, duration, status, country)
    }

    private fun toSearchResponse(el: Element, provider: MainAPI, baseUrl: String): SearchResponse? {
        return try {
            val linkEl = el.selectFirst("a") ?: return null
            val href = fixUrl(linkEl.attr("href"), baseUrl) ?: return null
            val title = el.selectFirst("h2.Title, .Title, h1.Title")?.text()?.trim() ?: return null
            val imgTag = el.selectFirst("div.Image img, div.TPost img, img")
            val rawPoster = imgTag?.attr("data-src")?.ifBlank { imgTag.attr("src") }
            val posterUrl = fixUrl(rawPoster, baseUrl)
            val epStr = el.selectFirst("span.mli-eps, span.mli-quality, span.label")?.text()
            val isSeries = epStr?.contains("TẬP", ignoreCase = true) == true ||
                epStr?.contains("HOÀN TẤT", ignoreCase = true) == true
            val epCount = durationRegex.find(epStr ?: "")?.value?.toIntOrNull()

            provider.newAnimeSearchResponse(
                title,
                href,
                if (isSeries) TvType.Anime else TvType.Movie
            ) {
                this.posterUrl = posterUrl
                if (epCount != null) {
                    addDubStatus(DubStatus.Subbed, epCount)
                } else {
                    addDubStatus(DubStatus.Subbed)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractRecommendations(doc: Document, provider: MainAPI, baseUrl: String): List<SearchResponse> =
        doc.select("div.MovieListRelated .TPostMv, section#single-home .TPostMv, div.Wdgt div.MovieListRelated .TPostMv")
            .mapNotNull { toSearchResponse(it, provider, baseUrl) }

    private fun extractPosterUrl(doc: Document, baseUrl: String): String? {
        val poster = doc.selectFirst("div.TPost.Single div.Image figure.Objf img")
            ?.attr("src")?.takeIf { it.isNotBlank() }
        val metaImg = doc.select("meta[property=og:image], meta[itemprop=image]")
            .mapNotNull { it.attr("content") }
            .firstOrNull { it.isNotBlank() }
        return fixUrl(poster ?: metaImg, baseUrl)
    }

    private fun extractBannerUrl(doc: Document, baseUrl: String, fallbackPoster: String?): String? {
        val banner = doc.selectFirst("div.TPostBg.Objf img.TPostBg")?.attr("src")
        return if (banner.isNullOrBlank() || banner.contains("default/images/bg", ignoreCase = true)) {
            fallbackPoster
        } else {
            fixUrl(banner, baseUrl)
        }
    }

    private suspend fun toLoadResponse(
        doc: Document,
        provider: MainAPI,
        infoUrl: String,
        baseUrl: String,
        watchPageDoc: Document?,
        genres: List<String>,
        year: Int?,
        rating: Float?,
        duration: Int?,
        status: ShowStatus?,
        country: String,
        isUpcoming: Boolean,
        incomingUrl: String
    ): LoadResponse? {
        return try {
            val title = doc.selectFirst("h1.Title, h1, .Title, header h1")?.text()?.trim()
                ?: doc.selectFirst("meta[property=og:title], meta[name=title]")?.attr("content")
                    ?.substringBefore("|")?.substringBefore(" Tập")?.trim()
                ?: return null

            val posterImg = extractPosterUrl(doc, baseUrl)
            val bannerImg = extractBannerUrl(doc, baseUrl, posterImg)
            val plot = doc.selectFirst("div.Description")?.text()?.trim()

            val actors = doc.select("div#MvTb-Cast ul.ListCast li a, div.Cast-list li a")
                .mapNotNull { el ->
                    val name = el.attr("title").removePrefix("Nhân vật ").trim()
                    if (name.isBlank()) return@mapNotNull null
                    val img = fixUrl(el.selectFirst("img")?.attr("src"), baseUrl)
                    ActorData(Actor(name, img))
                }

            val recs = extractRecommendations(doc, provider, baseUrl)
            val eps = watchPageDoc?.let { parseEpisodes(it) } ?: emptyList()

            runCatching {
                ProviderDomainMigration.repairShow(provider, incomingUrl, infoUrl, eps.size)
            }

            val finalTvType = when {
                title.contains("movie", ignoreCase = true) || title.contains("phim lẻ", ignoreCase = true) ->
                    TvType.AnimeMovie
                country.contains("nhật bản") || genres.any { it.contains("Anime", ignoreCase = true) } ->
                    TvType.Anime
                genres.any { it.contains("hoạt hình", ignoreCase = true) } ->
                    TvType.Cartoon
                else -> TvType.Anime
            }

            if (isUpcoming) {
                return provider.newAnimeLoadResponse(title, infoUrl, TvType.Anime) {
                    this.posterUrl = posterImg
                    this.backgroundPosterUrl = bannerImg
                    this.plot = plot
                    this.tags = genres
                    this.year = year
                    this.score = rating?.let { Score.from10(it) }
                    this.actors = actors
                    this.recommendations = recs
                    this.comingSoon = true
                }
            }

            val singleVideo = finalTvType == TvType.Movie ||
                finalTvType == TvType.AnimeMovie ||
                (eps.size <= 1 && status == ShowStatus.Completed)

            if (singleVideo) {
                val watchUrl = doc.selectFirst("a[href*=\"xem-phim\"]")?.attr("href")
                    ?.takeIf { it.isNotBlank() }?.let { fixUrl(it, baseUrl) }
                    ?: "${infoUrl.trimEnd('/')}/xem-phim.html"
                val movieServers = parseServersBroadly(watchPageDoc ?: doc, watchUrl)
                println("AVS: phim lẻ ($title) → ${movieServers.size} server, watch=$watchUrl")

                val dataUrl = if (movieServers.isNotEmpty()) {
                    JSONArray(
                        movieServers.map { s ->
                            JSONObject().apply {
                                put("groupName", s.groupName)
                                put("hash", s.hash)
                                put("id", s.id)
                                put("href", s.href)
                            }
                        }
                    ).toString()
                } else {
                    watchUrl
                }

                return provider.newMovieLoadResponse(title, infoUrl, finalTvType, dataUrl) {
                    this.posterUrl = posterImg
                    this.backgroundPosterUrl = bannerImg
                    this.plot = plot
                    this.tags = genres
                    this.year = year
                    this.score = rating?.let { Score.from10(it) }
                    this.actors = actors
                    this.recommendations = recs
                    this.duration = duration
                }
            }

            provider.newAnimeLoadResponse(title, infoUrl, finalTvType) {
                this.posterUrl = posterImg
                this.backgroundPosterUrl = bannerImg
                this.plot = plot
                this.tags = genres
                this.year = year
                this.score = rating?.let { Score.from10(it) }
                this.actors = actors
                this.recommendations = recs
                this.episodes = mutableMapOf(DubStatus.Subbed to eps)
                this.showStatus = status ?: if (eps.isNotEmpty()) ShowStatus.Ongoing else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseEpisodes(document: Document): List<Episode> {
        val episodesMap = linkedMapOf<String, MutableList<ServerData>>()
        val serverGroups = document.select("div.server-group, li.backup-server")

        if (serverGroups.isNotEmpty()) {
            for (group in serverGroups) {
                val groupName = group.selectFirst("h3.server-name, h3.server-title, .server-name")
                    ?.text()?.trim() ?: "VIP"
                for (epEl in group.select("ul.list-episode > li > a.btn-episode, div.list-episode a, .list-episode a")) {
                    val epNum = epEl.attr("title").ifBlank { epEl.text() }.trim()
                    val hash = epEl.attr("data-hash")
                    val id = epEl.attr("data-id")
                    val href = epEl.attr("href")
                    if (hash.isNotBlank()) {
                        episodesMap.getOrPut(epNum) { mutableListOf() }
                            .add(ServerData(groupName, hash, id, href))
                    }
                }
            }
        } else {
            for (epEl in document.select("ul.list-episode > li > a.btn-episode, div.list-episode a, .list-episode a")) {
                val epNum = epEl.attr("title").ifBlank { epEl.text() }.trim()
                val hash = epEl.attr("data-hash")
                val id = epEl.attr("data-id")
                val href = epEl.attr("href")
                if (hash.isNotBlank()) {
                    episodesMap.getOrPut(epNum) { mutableListOf() }
                        .add(ServerData("VIP", hash, id, href))
                }
            }
        }

        return episodesMap.entries.map { (epName, sourceList) ->
            val epFloat = epNumRegex.findAll(epName).lastOrNull()?.value
                ?.replace(',', '.')?.toFloatOrNull() ?: Float.MAX_VALUE
            Triple(epName, sourceList, epFloat)
        }.sortedBy { it.third }.map { (epName, sourceList, _) ->
            val jsonArr = JSONArray()
            for (s in sourceList) {
                jsonArr.put(
                    JSONObject().apply {
                        put("groupName", s.groupName)
                        put("hash", s.hash)
                        put("id", s.id)
                        put("href", s.href)
                    }
                )
            }
            newEpisode(jsonArr.toString()) {
                this.name = epName
            }
        }
    }

    private fun parseServersBroadly(doc: Document, href: String): List<ServerData> {
        val out = mutableListOf<ServerData>()
        for (el in doc.select("a[data-hash], a.btn-episode, a.episode-link")) {
            val hash = el.attr("data-hash")
            if (hash.isBlank() || out.any { it.hash == hash }) continue
            val groupName = el.closest("div.server-group")
                ?.selectFirst("h3.server-name, h3.server-title, .server-name")
                ?.text()?.trim()
                ?: el.closest("div.server, .list-server, .server-list")
                    ?.selectFirst(".server-name, h3, .title")
                    ?.text()?.trim()
                ?: "AnimeVsub"
            out.add(ServerData(groupName, hash, el.attr("data-id"), href))
        }
        return out
    }

    private fun encodeUri(value: String?): String {
        if (value == null) return ""
        return try {
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        } catch (_: Exception) {
            value
        }
    }

    private fun fixUrl(url: String?, baseUrl: String): String? {
        val clean = url?.takeIf { it.isNotBlank() } ?: return null
        return when {
            clean.startsWith("http") -> clean
            clean.startsWith("//") -> "https:$clean"
            else -> URL(URL(baseUrl), clean).toString()
        }
    }
}
