package recloudstream.abyss

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AbyssPlayer {
    private const val TAG = "AbyssPlayer"
    const val RELAY_HOST = "hydrax-relay.internal"
    private const val FRAGMENT_SIZE = 2097152L
    private const val CACHE_SEGMENTS = 12
    private const val PRELOAD = 3
    private const val ABYSS_BASE_URL = "https://abysscdn.com"
    private const val CDN_REFERER_FALLBACK = "https://abysscdn.com/"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val DEFAULT_HOSTS = listOf(
        "abysscdn.com",
        "abyssplayer.com",
        "abyss.ahay.stream",
        "playhydrax.com",
        "zplayer.io",
        "iamcdn.net",
        "short.ink",
        "short.icu"
    )

    private val mapper: ObjectMapper = jacksonObjectMapper()
    private val cloudflareKiller = CloudflareKiller()
    private val client: OkHttpClient by lazy { OkHttpClient.Builder().build() }
    private val prefetchPool: ExecutorService = Executors.newFixedThreadPool(2)

    private val cdnRefererOk = ConcurrentHashMap<String, String>()
    private val sizeCache = ConcurrentHashMap<String, Long>()
    private val sizeProbed = ConcurrentHashMap<String, Boolean>()
    private val warmSeg0 = ConcurrentHashMap<String, ByteArray>()

    val interceptor: Interceptor = Interceptor { chain -> serve(chain) }

    fun matches(url: String, extraHosts: List<String> = emptyList()): Boolean {
        val host = hostOf(url) ?: return false
        return (DEFAULT_HOSTS + extraHosts).any { host.contains(it, ignoreCase = true) }
    }

    fun isRelayUrl(url: String): Boolean = url.contains(RELAY_HOST, ignoreCase = true)

    private fun hostOf(url: String): String? {
        return runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun videoId(url: String): String? {
        val host = hostOf(url) ?: return url.takeIf { it.isNotBlank() }
        val fromQuery = runCatching { URI(url).query }.getOrNull()
            ?.split("&")
            ?.map { it.split("=", limit = 2) }
            ?.firstOrNull { it.getOrNull(0).equals("v", ignoreCase = true) }
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }

        val fromPath = url.substringAfterLast("/")
            .substringBefore("?")
            .substringBefore("&")
            .substringBefore("#")
            .takeIf { it.isNotBlank() }

        val isKnownHost = host.contains("short.ink") ||
            host.contains("short.icu") ||
            host.contains("abyssplayer.com") ||
            host.contains("abysscdn.com") ||
            host.contains("playhydrax.com") ||
            host.contains("zplayer.io") ||
            host.contains("player-cdn.com") ||
            host.contains("abyss.ahay.stream") ||
            host.contains("iamcdn.net")

        if (!isKnownHost) return url
        return fromQuery ?: fromPath
    }

    suspend fun getLinks(
        embedUrl: String,
        providerName: String,
        serverName: String? = null,
        referer: String = "",
        extraHosts: List<String> = emptyList(),
        qualityInName: Boolean = false
    ): List<ExtractorLink> {
        val id = videoId(embedUrl) ?: return emptyList()
        val meta = fetchMetadata(embedUrl, id, referer) ?: return emptyList()
        val displayBase = serverName?.takeIf { it.isNotBlank() } ?: "$providerName HY"
        val cdnReferer = cdnRefererFor(embedUrl, meta.pageUrl, extraHosts)

        Log.d(
            TAG,
            "getLinks: id=$id md5=${meta.md5Id} domains=${meta.domains} sources=${meta.sources.size} cdnReferer=$cdnReferer"
        )

        val candidates = meta.sources.mapIndexedNotNull { index, source ->
            if (source.sub.isBlank()) return@mapIndexedNotNull null
            val base = meta.baseFor(source.sub, index) ?: return@mapIndexedNotNull null
            val res = source.label.filter { it.isDigit() }.toIntOrNull() ?: 0
            Triple(source, base, res)
        }.sortedByDescending { it.third }

        return candidates.map { (source, base, _) ->
            val url = buildRelayUrl(base, meta.md5Id, source.resId, source.size, cdnReferer)
            val name = if (qualityInName) "$displayBase · ${source.label}" else displayBase
            Log.d(
                TAG,
                "getLinks: emit ${source.label} res=${source.resId} size=${source.size} base=$base"
            )
            newExtractorLink(providerName, name, url, ExtractorLinkType.VIDEO) {
                this.referer = referer
                this.quality = 0
            }
        }
    }

    private fun originOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val scheme = uri.scheme?.takeIf { it.startsWith("http") } ?: "https"
        return "$scheme://$host/"
    }

    private fun cdnRefererFor(embedUrl: String, pageUrl: String?, extraHosts: List<String>): String {
        if (matches(embedUrl, extraHosts)) {
            originOf(embedUrl)?.let { return it }
        }
        return originOf(pageUrl) ?: CDN_REFERER_FALLBACK
    }

    fun buildRelayUrl(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        size: Long,
        cdnReferer: String
    ): String {
        val encodedBase = URLEncoder.encode(baseUrl, "UTF-8")
        val encodedRef = URLEncoder.encode(cdnReferer, "UTF-8")
        return "https://$RELAY_HOST/video.mp4?base=$encodedBase&md5=$md5Id&res=$resId&size=$size&ref=$encodedRef"
    }

    private data class AbyssSource(
        val label: String,
        val resId: Int,
        val size: Long,
        val sub: String
    )

    private class AbyssMeta(
        val md5Id: Long,
        val domains: List<String>,
        val sources: List<AbyssSource>,
        val pageUrl: String?
    ) {
        fun baseFor(sub: String, index: Int = -1): String? {
            domains.firstOrNull { it.contains(sub, ignoreCase = true) }?.let { d ->
                return if (d.startsWith("http")) d else "https://$d"
            }
            val domain = (if (index >= 0) domains.getOrNull(index) else null)
                ?: domains.firstOrNull()
                ?: return null
            val suffix = domain.substringAfter(".", "").ifBlank { domain }
            return "https://$sub.$suffix"
        }
    }

    private fun metadataCandidates(embedUrl: String, id: String): List<String> {
        val out = linkedSetOf<String>()
        if (embedUrl.startsWith("http")) {
            out.add(embedUrl)
        }
        val h = hostOf(embedUrl)
        if (h != null) {
            val scheme = runCatching { URI(embedUrl).scheme }.getOrNull() ?: "https"
            out.add("$scheme://$h/$id")
            if (!embedUrl.contains("?v=")) {
                out.add("$scheme://$h/?v=$id")
            }
        }
        out.add("$CDN_REFERER_FALLBACK$id")
        out.add("$ABYSS_BASE_URL/?v=$id")
        out.add("https://playhydrax.com/?v=$id")
        return out.toList()
    }

    private suspend fun fetchMetadata(embedUrl: String, id: String, referer: String): AbyssMeta? {
        var pageUrl: String? = null
        var html: String? = null

        for (url in metadataCandidates(embedUrl, id)) {
            val fetched = runCatching {
                val text = app.get(
                    url = url,
                    headers = mapOf(
                        "Referer" to referer,
                        "User-Agent" to UA
                    ),
                    timeout = 15_000L,
                    interceptor = cloudflareKiller
                ).text
                if (text.contains("datas")) {
                    pageUrl = url
                    text
                } else {
                    null
                }
            }.getOrNull()
            if (fetched != null) {
                html = fetched
                break
            }
        }

        if (html == null) {
            Log.d(TAG, "fetchMetadata: không lấy được trang có `datas` từ $id")
            return null
        }

        val scriptHtml = Jsoup.parse(html).select("script")
            .map { it.html() }
            .firstOrNull { it.contains("datas") }
            ?: return null

        val b64 = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(scriptHtml)?.groupValues?.getOrNull(1)
            ?: return null

        val datas = runCatching {
            val decoded = Base64.decode(b64, Base64.DEFAULT)
            mapper.readTree(String(decoded, Charsets.ISO_8859_1))
        }.getOrNull() ?: return null

        val slug = datas.text("slug")
        val md5Id = datas.num("md5_id") ?: return null
        val userId = datas.num("user_id") ?: return null
        if (slug.isBlank()) return null

        val mediaKey = md5Key("$userId:$slug:$md5Id".toByteArray(Charsets.UTF_8))
        val mediaJson = runCatching {
            val rawMedia = datas.get("media")?.asText() ?: ""
            val ct = ByteArray(rawMedia.length) { i -> (rawMedia[i].code and 0xFF).toByte() }
            String(aesCtr(mediaKey, ct), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val mp4 = runCatching { mapper.readTree(mediaJson).get("mp4") }.getOrNull() ?: return null
        val domains = mp4.get("domains")?.mapNotNull { it.asText()?.trim()?.takeIf(String::isNotBlank) }
            ?: emptyList()
        val sourcesNode = mp4.get("sources")
        if (sourcesNode == null || !sourcesNode.isArray || domains.isEmpty()) return null

        val sources = sourcesNode.mapNotNull { n ->
            val resId = n.get("res_id")?.asInt() ?: return@mapNotNull null
            val size = n.get("size")?.asLong() ?: return@mapNotNull null
            if (size <= 0) return@mapNotNull null
            val label = n.text("label").ifBlank { "Auto" }
            AbyssSource(label, resId, size, n.text("sub"))
        }
        if (sources.isEmpty()) return null

        val meta = AbyssMeta(md5Id, domains, sources, pageUrl)
        runCatching {
            val cdnRef = originOf(pageUrl) ?: CDN_REFERER_FALLBACK
            val base = meta.baseFor(sources.first().sub) ?: return@runCatching
            prefetchPool.execute {
                runCatching {
                    probeSize(base, md5Id, sources.first().resId, sources.first().size, cdnRef)
                }
            }
        }
        return meta
    }

    private fun JsonNode?.text(k: String): String =
        this?.get(k)?.asText()?.trim() ?: ""

    private fun JsonNode?.num(k: String): Long? =
        this?.get(k)?.asLong()

    private fun md5hex(data: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(data)
        return buildString(d.size * 2) {
            for (b in d) append(String.format("%02x", b.toInt() and 0xFF))
        }
    }

    private fun md5Key(material: ByteArray): ByteArray =
        md5hex(material).toByteArray(Charsets.US_ASCII)

    private fun aesCtr(key: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(0, 16)))
        return c.doFinal(data)
    }

    internal fun tokenFor(path: String, sizeKey: Long): String {
        val keyBytes = sizeKey.toString().map { ch ->
            if (ch.isDigit()) ch.digitToInt().toByte() else ch.code.toByte()
        }.toByteArray()
        val key = md5Key(keyBytes)
        val enc = aesCtr(key, path.toByteArray(Charsets.UTF_8))
        val first = Base64.encodeToString(enc, Base64.NO_WRAP or Base64.URL_SAFE)
        return Base64.encodeToString(first.toByteArray(Charsets.US_ASCII), Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private fun refererCandidates(suggested: String): List<String> =
        listOf(suggested, CDN_REFERER_FALLBACK).filter { it.isNotBlank() }.distinct()

    private fun requestSegment(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        totalSize: Long,
        index: Int,
        referer: String
    ): ByteArray {
        val path = "/mp4/$md5Id/$resId/$totalSize/$FRAGMENT_SIZE/$index"
        val token = tokenFor(path, totalSize)
        val url = "$baseUrl/sora/$totalSize/$token"
        val known = cdnRefererOk[baseUrl]
        val candidates = if (known != null) listOf(known) else refererCandidates(referer)
        var lastCode = 0

        for (ref in candidates) {
            val req = Request.Builder()
                .url(url)
                .header("Referer", ref)
                .header("User-Agent", UA)
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        cdnRefererOk[baseUrl] = ref
                        return resp.body?.bytes() ?: ByteArray(0)
                    }
                    lastCode = resp.code
                    if (resp.code != 403) {
                        Log.e(TAG, "segment $index -> HTTP ${resp.code} (ref=$ref)")
                        return ByteArray(0)
                    }
                    Log.d(TAG, "segment $index 403 với ref=$ref → thử referer khác")
                }
            } catch (e: Exception) {
                Log.e(TAG, "segment $index ERR ${e.javaClass.simpleName}: ${e.message}")
                return ByteArray(0)
            }
        }
        Log.e(TAG, "segment $index -> HTTP $lastCode (mọi Referer đều bị từ chối: $candidates)")
        return ByteArray(0)
    }

    private fun sizeKey(baseUrl: String, md5Id: Long, resId: Int): String = "$baseUrl|$md5Id|$resId"

    private fun probeSize(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        declaredTotalSize: Long,
        referer: String = CDN_REFERER_FALLBACK
    ): Pair<Long, ByteArray?> {
        return try {
            val seg0 = requestSegment(baseUrl, md5Id, resId, declaredTotalSize, 0, referer)
            if (seg0.size < 32) return declaredTotalSize to null
            val ftypSz = readBE32(seg0, 0)
            if (String(seg0, 4, 4, Charsets.US_ASCII) == "ftyp" && ftypSz > 0) {
                var off = ftypSz.toInt()
                val sig = "mdat".toByteArray(Charsets.US_ASCII)
                var mdatOff = -1
                while (off + 4 <= seg0.size) {
                    var ok = true
                    for (k in 0 until 4) {
                        if (seg0[off + k] != sig[k]) {
                            ok = false
                            break
                        }
                    }
                    if (ok) {
                        mdatOff = off
                        break
                    }
                    off++
                }
                if (mdatOff < 8) return declaredTotalSize to seg0
                val mdatSz = readBE32(seg0, mdatOff - 4)
                if (mdatSz <= 8) return declaredTotalSize to seg0
                val real = (mdatOff - 4) + mdatSz
                if (real > declaredTotalSize) {
                    Log.d(TAG, "size sửa: $declaredTotalSize -> $real")
                    real to seg0
                } else {
                    declaredTotalSize to seg0
                }
            } else {
                declaredTotalSize to seg0
            }
        } catch (_: Exception) {
            declaredTotalSize to null
        }
    }

    private fun resolveSize(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        declared: Long,
        referer: String
    ): Long {
        val key = sizeKey(baseUrl, md5Id, resId)
        sizeCache[key]?.let { return it }
        if (sizeProbed.putIfAbsent(key, true) != null) {
            return sizeCache[key] ?: declared
        }
        val (size, seg0) = probeSize(baseUrl, md5Id, resId, declared, referer)
        sizeCache[key] = size
        if (seg0 != null && seg0.isNotEmpty()) {
            warmSeg0[key] = seg0
        }
        return size
    }

    private fun readBE32(data: ByteArray, off: Int): Long {
        return ((data[off].toLong() and 0xFF) shl 24) or
            ((data[off + 1].toLong() and 0xFF) shl 16) or
            ((data[off + 2].toLong() and 0xFF) shl 8) or
            (data[off + 3].toLong() and 0xFF)
    }

    private data class ServeRange(
        val start: Long,
        val end: Long,
        val partial: Boolean
    )

    private fun serve(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.host.equals(RELAY_HOST, ignoreCase = true)) {
            return chain.proceed(request)
        }
        val baseUrl = request.url.queryParameter("base")
            ?: return errorResponse(request, 500, "missing base")
        val md5Id = request.url.queryParameter("md5")?.toLongOrNull()
            ?: return errorResponse(request, 500, "missing md5")
        val resId = request.url.queryParameter("res")?.toIntOrNull()
            ?: return errorResponse(request, 500, "missing res")
        val declared = request.url.queryParameter("size")?.toLongOrNull()
            ?: return errorResponse(request, 500, "missing size")
        if (declared <= 0) return errorResponse(request, 500, "bad size")

        val referer = request.url.queryParameter("ref") ?: CDN_REFERER_FALLBACK
        val totalSize = resolveSize(baseUrl, md5Id, resId, declared, referer)
        val warm = warmSeg0.remove(sizeKey(baseUrl, md5Id, resId))
        val range = parseRange(request.header("Range"), totalSize)
            ?: return errorResponse(
                request,
                416,
                "range not satisfiable",
                mapOf(
                    "Content-Range" to "bytes */$totalSize",
                    "Accept-Ranges" to "bytes"
                )
            )

        Log.d(
            TAG,
            "serve ${request.header("Range") ?: "full"} -> ${range.start}-${range.end}/$totalSize"
        )

        val body = RelayBody(
            baseUrl = baseUrl,
            md5Id = md5Id,
            resId = resId,
            totalSize = totalSize,
            startByte = range.start,
            endByteInclusive = range.end,
            referer = referer,
            warmSegment = if (range.start == 0L) warm else null
        )

        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .header("Accept-Ranges", "bytes")
            .header("Content-Type", "video/mp4")
            .header("Content-Length", ((range.end - range.start) + 1).toString())
            .body(body)

        return if (range.partial) {
            builder
                .header("Content-Range", "bytes ${range.start}-${range.end}/$totalSize")
                .code(206)
                .message("Partial Content")
                .build()
        } else {
            builder.code(200).message("OK").build()
        }
    }

    private fun parseRange(header: String?, totalSize: Long): ServeRange? {
        val full = ServeRange(0L, totalSize - 1, false)
        if (header.isNullOrBlank()) return full
        val m = Regex("""bytes\s*=\s*(\d*)\s*-\s*(\d*)""", RegexOption.IGNORE_CASE).find(header)
            ?: return full
        val from = m.groupValues[1]
        val to = m.groupValues[2]
        if (from.isEmpty() && to.isEmpty()) return full
        if (from.isEmpty()) {
            val tail = to.toLongOrNull() ?: return full
            if (tail <= 0) return null
            val len = tail.coerceAtMost(totalSize)
            return ServeRange(totalSize - len, totalSize - 1, true)
        }
        val start = from.toLongOrNull() ?: return full
        if (start >= totalSize) return null
        val end = (to.toLongOrNull() ?: (totalSize - 1)).coerceAtMost(totalSize - 1)
        if (start > end) return null
        return ServeRange(start, end, true)
    }

    private fun errorResponse(
        request: Request,
        code: Int,
        message: String,
        extra: Map<String, String> = emptyMap()
    ): Response {
        Log.e(TAG, "relay $code: $message (${request.url})")
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message)
            .header("Content-Length", "0")
            .body("".toResponseBody(null))
        for ((k, v) in extra) builder.header(k, v)
        return builder.build()
    }

    internal class RelayBody(
        private val baseUrl: String,
        private val md5Id: Long,
        private val resId: Int,
        private val totalSize: Long,
        private val startByte: Long,
        private val endByteInclusive: Long,
        private val referer: String,
        warmSegment: ByteArray?
    ) : ResponseBody() {
        private val pool: ExecutorService = Executors.newFixedThreadPool(4)
        private val cache = object : LinkedHashMap<Int, ByteArray>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean {
                return size > CACHE_SEGMENTS
            }
        }
        private var currentPos: Long = startByte
        private val currentBuffer = Buffer()

        init {
            if (warmSegment != null && startByte == 0L) {
                synchronized(cache) {
                    cache[0] = warmSegment
                }
            }
        }

        override fun contentType(): MediaType? = "video/mp4".toMediaTypeOrNull()

        override fun contentLength(): Long = (endByteInclusive - startByte) + 1

        override fun source(): BufferedSource {
            return object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (currentPos > endByteInclusive) return -1L
                    if (currentBuffer.exhausted()) {
                        val segIndex = (currentPos / FRAGMENT_SIZE).toInt()
                        val segStart = segIndex * FRAGMENT_SIZE
                        val bytes = fetch(segIndex)
                        if (bytes.isEmpty()) {
                            Log.e(TAG, "relay: mảnh $segIndex rỗng (pos=$currentPos)")
                            return -1L
                        }
                        val offset = (currentPos - segStart).toInt().coerceIn(0, bytes.size)
                        currentBuffer.write(bytes, offset, bytes.size - offset)
                    }
                    val remaining = (endByteInclusive - currentPos) + 1
                    val toRead = minOf(byteCount, minOf(remaining, currentBuffer.size))
                    if (toRead <= 0) return -1L
                    val n = currentBuffer.read(sink, toRead)
                    if (n > 0) currentPos += n
                    return n
                }

                override fun timeout(): Timeout = Timeout.NONE

                override fun close() {
                    runCatching { pool.shutdownNow() }
                }
            }.buffer()
        }

        private fun fetch(index: Int): ByteArray {
            synchronized(cache) {
                cache[index]?.let { return it }
            }
            val endSeg = (endByteInclusive / FRAGMENT_SIZE).toInt()
            val last = minOf(index + PRELOAD, endSeg)
            val latch = CountDownLatch((last - index) + 1)
            val results = ConcurrentHashMap<Int, ByteArray>()

            for (seg in index..last) {
                pool.execute {
                    try {
                        val data = requestSegment(baseUrl, md5Id, resId, totalSize, seg, referer)
                        if (data.isNotEmpty()) {
                            results[seg] = data
                        }
                    } catch (_: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()

            val main = results[index]
            for (i in index until last) {
                results[i]?.let { data ->
                    synchronized(cache) {
                        cache[i] = data
                    }
                }
            }
            if (main == null) {
                Log.e(TAG, "fetch: mảnh $index rỗng (size=$totalSize md5=$md5Id res=$resId)")
            }
            return main ?: ByteArray(0)
        }
    }
}
