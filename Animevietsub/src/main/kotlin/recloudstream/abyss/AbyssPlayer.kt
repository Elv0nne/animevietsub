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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * High-performance Abyss / Hydrax ("HY") player & relay interceptor for AnimeVietsub.
 *
 * Upgraded with:
 * - Zero-copy progressive streaming (no 8 MiB synchronous latch.await() stall on play/seek)
 * - Shared RAM-scaled LRU segment cache across all Range requests (no per-Range ExecutorService leak)
 * - Urgent promotion + immediate HTTP Call cancellation on seek
 * - Multi-domain CDN failover & EWMA host health tracking
 * - Adaptive prefetch window scaled by real-time EWMA throughput
 * - Incremental MP4 box-walking header correction (no blind "mdat" scan inside moov)
 * - Metadata cache with single-flight deduplication + ThreadLocal MD5/AES-CTR crypto
 */
object AbyssPlayer {
    private const val TAG = "AbyssPlayer"
    const val RELAY_HOST = "hydrax-relay.internal"
    private const val FRAGMENT_SIZE = 2097152L
    private const val ABYSS_BASE_URL = "https://abysscdn.com"
    private const val CDN_REFERER_FALLBACK = "https://abysscdn.com/"
    private const val EMBED_TIMEOUT_SEC = 10L
    private const val META_TTL_MS = 10 * 60 * 1000L
    private const val MAX_META_CACHE = 48
    private const val MAX_CORRECTION_CACHE = 64
    private const val MAX_DOMAIN_POOL_CACHE = 64
    private const val STREAM_READ_BUF_BYTES = 32 * 1024
    private const val SEGMENT_WAIT_TIMEOUT_MS = 45_000L
    private const val MAX_PLAUSIBLE_EXTRA_BYTES = 1_000_000L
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

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val DATAS_REGEX = Regex("""const\s+datas\s*=\s*"([^"]*)"""")
    private val RANGE_REGEX = Regex("""bytes\s*=\s*(\d*)\s*-\s*(\d*)""", RegexOption.IGNORE_CASE)
    private val CONTAINER_TYPES = setOf("trak", "mdia", "minf", "stbl", "dinf", "edts", "udta", "mvex")

    private val mapper: ObjectMapper = jacksonObjectMapper()
    private val cloudflareKiller = CloudflareKiller()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply { maxRequests = 32; maxRequestsPerHost = 12 })
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .build()
    }

    // RAM-scaled global segment cache shared across all Range requests (32/48/64 MiB).
    private val segmentCacheMaxBytes: Long = run {
        val heapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        when {
            heapMb <= 192L -> 32L * 1024 * 1024
            heapMb <= 384L -> 48L * 1024 * 1024
            else -> 64L * 1024 * 1024
        }
    }

    private val segmentCache = ByteLruCache(segmentCacheMaxBytes)
    private val inflight = ConcurrentHashMap<String, ProgressiveSegment>()

    // ThreadLocal crypto instances + cached AES Key/IV per file size.
    private val md5Local = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("MD5")
    }
    private val aesCtrLocal = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance("AES/CTR/NoPadding")
    }
    private val numberKeyCache = object : LinkedHashMap<Long, Pair<SecretKeySpec, IvParameterSpec>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<SecretKeySpec, IvParameterSpec>>?): Boolean =
            size > 24
    }

    private val cdnRefererOk = ConcurrentHashMap<String, String>()
    private val metaCache = ConcurrentHashMap<String, Pair<Long, AbyssMeta>>()
    private val metaLocks = ConcurrentHashMap<String, Mutex>()

    private val domainPoolCache = object : LinkedHashMap<String, List<String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean =
            size > MAX_DOMAIN_POOL_CACHE
    }
    private val correctionCache = object : LinkedHashMap<String, CorrectionBox>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CorrectionBox>?): Boolean =
            size > MAX_CORRECTION_CACHE
    }
    private val correctionLocks = ConcurrentHashMap<String, Any>()
    private val hostHealth = HostHealthTracker()
    private val adaptivePrefetch = AdaptivePrefetchController(minAhead = 2, defaultAhead = 4, maxAhead = 6)

    @Volatile private var activeVideoKey: String? = null
    @Volatile private var activeSegIndex: Int = -1
    private val taskSeq = AtomicLong(0L)

    private val urgentExecutor = ThreadPoolExecutor(
        2, 6, 30, TimeUnit.SECONDS,
        SynchronousQueue<Runnable>(),
        ThreadFactory { r -> Thread(r, "abyss-urgent").apply { isDaemon = true } },
        ThreadPoolExecutor.CallerRunsPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    private val prefetchExecutor = ThreadPoolExecutor(
        3, 3, 30, TimeUnit.SECONDS,
        PriorityBlockingQueue<Runnable>(),
        ThreadFactory { r -> Thread(r, "abyss-prefetch").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    val interceptor: Interceptor = Interceptor { chain -> serve(chain) }

    // ===================== URL / host matching =====================

    fun matches(url: String, extraHosts: List<String> = emptyList()): Boolean {
        val host = hostOf(url) ?: return false
        return (DEFAULT_HOSTS + extraHosts).any { domain ->
            host.equals(domain, ignoreCase = true) || host.endsWith(".$domain", ignoreCase = true)
        }
    }

    fun isRelayUrl(url: String): Boolean = url.contains(RELAY_HOST, ignoreCase = true)

    private fun hostOf(url: String): String? =
        runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun videoId(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url.takeIf { it.isNotBlank() }
        val host = uri.host ?: return url.takeIf { it.isNotBlank() }
        val fromQuery = uri.rawQuery?.split("&")?.firstNotNullOfOrNull { pair ->
            val parts = pair.split("=", limit = 2)
            if (parts.size == 2 && parts[0].equals("v", ignoreCase = true) && parts[1].isNotBlank()) {
                runCatching { URLDecoder.decode(parts[1], "UTF-8") }.getOrDefault(parts[1])
            } else null
        }
        val fromPath = uri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val isKnownHost = DEFAULT_HOSTS.any { host.equals(it, true) || host.endsWith(".$it", true) } ||
            host.equals("player-cdn.com", true) || host.endsWith(".player-cdn.com", true)
        if (!isKnownHost) return url
        return fromQuery ?: fromPath
    }

    // ===================== Public API =====================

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

        val candidates = meta.sources.mapIndexedNotNull { index, source ->
            if (source.sub.isBlank()) return@mapIndexedNotNull null
            val bases = meta.allBasesFor(source.sub, index)
            if (bases.isEmpty()) return@mapIndexedNotNull null
            val res = source.label.filter { it.isDigit() }.toIntOrNull() ?: 0
            Triple(source, bases, res)
        }.sortedByDescending { it.third }

        candidates.forEach { (source, bases, _) ->
            registerDomainPool(bases.first(), meta.md5Id, source.resId, source.size, bases)
        }

        // Pre-warm only segment 0 of highest quality source.
        candidates.firstOrNull()?.let { (best, bases, _) ->
            warmUp(bases.first(), meta.md5Id, best.resId, best.size, cdnReferer)
        }

        return candidates.map { (source, bases, res) ->
            val url = buildRelayUrl(bases.first(), meta.md5Id, source.resId, source.size, cdnReferer)
            val name = if (qualityInName) "$displayBase · ${source.label}" else displayBase
            newExtractorLink(providerName, name, url, ExtractorLinkType.VIDEO) {
                this.referer = referer
                this.quality = res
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
        if (matches(embedUrl, extraHosts)) originOf(embedUrl)?.let { return it }
        return originOf(pageUrl) ?: CDN_REFERER_FALLBACK
    }

    fun buildRelayUrl(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        size: Long,
        cdnReferer: String
    ): String {
        val builder = "https://$RELAY_HOST/video.mp4".toHttpUrlOrNull()!!.newBuilder()
        return builder
            .addQueryParameter("base", baseUrl)
            .addQueryParameter("md5", md5Id.toString())
            .addQueryParameter("res", resId.toString())
            .addQueryParameter("size", size.toString())
            .addQueryParameter("ref", cdnReferer)
            .build()
            .toString()
    }

    // ===================== Metadata cache + single-flight =====================

    private data class AbyssSource(val label: String, val resId: Int, val size: Long, val sub: String)

    private class AbyssMeta(
        val md5Id: Long,
        val domains: List<String>,
        val sources: List<AbyssSource>,
        val pageUrl: String?
    ) {
        fun allBasesFor(sub: String, index: Int = -1): List<String> {
            val out = linkedSetOf<String>()
            domains.forEach { d ->
                if (d.contains(sub, ignoreCase = true)) {
                    out.add(if (d.startsWith("http")) d else "https://$d")
                }
            }
            val ordered = if (index in domains.indices) {
                listOf(domains[index]) + domains.filterIndexed { i, _ -> i != index }
            } else {
                domains
            }
            ordered.forEach { domain ->
                val trimmed = domain.trim().trimEnd('.')
                val suffix = if (trimmed.count { it == '.' } >= 2) trimmed.substringAfter('.') else trimmed
                if (suffix.isNotBlank()) out.add("https://$sub.$suffix")
            }
            return out.toList()
        }
    }

    private fun metadataCandidates(embedUrl: String, id: String): List<String> {
        val out = linkedSetOf<String>()
        if (embedUrl.startsWith("http")) out.add(embedUrl)
        val h = hostOf(embedUrl)
        if (h != null) {
            val scheme = runCatching { URI(embedUrl).scheme }.getOrNull() ?: "https"
            out.add("$scheme://$h/$id")
            if (!embedUrl.contains("?v=")) out.add("$scheme://$h/?v=$id")
        }
        out.add("$CDN_REFERER_FALLBACK$id")
        out.add("$ABYSS_BASE_URL/?v=$id")
        out.add("https://playhydrax.com/?v=$id")
        return out.toList()
    }

    private suspend fun fetchMetadata(embedUrl: String, id: String, referer: String): AbyssMeta? {
        val now = System.currentTimeMillis()
        metaCache[id]?.let { if (it.first > now) return it.second }

        val mutex = metaLocks[id] ?: Mutex().let { metaLocks.putIfAbsent(id, it) ?: it }
        return try {
            mutex.withLock {
                val nowLocked = System.currentTimeMillis()
                metaCache[id]?.let { if (it.first > nowLocked) return@withLock it.second }
                val meta = fetchMetadataUncached(embedUrl, id, referer)
                if (meta != null) {
                    if (metaCache.size >= MAX_META_CACHE) {
                        metaCache.entries.removeAll { it.value.first <= nowLocked }
                        if (metaCache.size >= MAX_META_CACHE) metaCache.clear()
                    }
                    metaCache[id] = (nowLocked + META_TTL_MS) to meta
                }
                meta
            }
        } finally {
            metaLocks.remove(id, mutex)
        }
    }

    private suspend fun fetchMetadataUncached(embedUrl: String, id: String, referer: String): AbyssMeta? {
        var pageUrl: String? = null
        var html: String? = null

        for (url in metadataCandidates(embedUrl, id)) {
            val fetched = try {
                val resp = app.get(
                    url = url,
                    headers = mapOf("Referer" to referer, "User-Agent" to UA),
                    timeout = EMBED_TIMEOUT_SEC,
                    interceptor = cloudflareKiller
                )
                if (resp.code == 404 || resp.code == 410) {
                    null
                } else {
                    val text = resp.text
                    if (text.contains("datas")) {
                        pageUrl = url
                        text
                    } else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (fetched != null) {
                html = fetched
                break
            }
            delay(100)
        }

        if (html == null) {
            Log.d(TAG, "fetchMetadata: không lấy được trang có `datas` từ $id")
            return null
        }

        // Fast direct regex extraction (no full Jsoup DOM parse needed).
        val b64 = DATAS_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null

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
            String(aesCtrDecrypt(mediaKey, ct), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val mp4 = runCatching { mapper.readTree(mediaJson).get("mp4") }.getOrNull() ?: return null
        val domains = mp4.get("domains")?.mapNotNull { it.asText()?.trim()?.takeIf(String::isNotBlank) }
            ?: emptyList()
        val sourcesNode = mp4.get("sources")
        if (sourcesNode == null || !sourcesNode.isArray || domains.isEmpty()) return null

        val sources = sourcesNode.mapNotNull { n ->
            val resId = n.get("res_id")?.asInt() ?: return@mapNotNull null
            val size = n.get("size")?.asLong() ?: return@mapNotNull null
            if (size <= 0L) return@mapNotNull null
            val label = n.text("label").ifBlank { "Auto" }
            AbyssSource(label, resId, size, n.text("sub"))
        }
        if (sources.isEmpty()) return null

        return AbyssMeta(md5Id, domains, sources, pageUrl)
    }

    private fun JsonNode?.text(k: String): String = this?.get(k)?.asText()?.trim() ?: ""
    private fun JsonNode?.num(k: String): Long? = this?.get(k)?.asLong()

    // ===================== Fast ThreadLocal Crypto =====================

    private fun bytesToHexLower(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    private fun md5hex(data: ByteArray): String {
        val md = md5Local.get()!!
        md.reset()
        return bytesToHexLower(md.digest(data))
    }

    private fun md5Key(material: ByteArray): ByteArray =
        md5hex(material).toByteArray(Charsets.US_ASCII)

    private fun keySpecAndIvForNumber(sizeKey: Long): Pair<SecretKeySpec, IvParameterSpec> {
        synchronized(numberKeyCache) {
            numberKeyCache[sizeKey]?.let { return it }
        }
        val str = sizeKey.toString()
        val digits = ByteArray(str.length) { i ->
            val c = str[i]
            if (c.isDigit()) (c - '0').toByte() else c.code.toByte()
        }
        val keyBytes = md5Key(digits)
        val pair = SecretKeySpec(keyBytes, "AES") to IvParameterSpec(keyBytes.copyOfRange(0, 16))
        synchronized(numberKeyCache) { numberKeyCache[sizeKey] = pair }
        return pair
    }

    private fun aesCtrDecrypt(key: ByteArray, data: ByteArray): ByteArray {
        val c = aesCtrLocal.get()!!
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(0, 16)))
        return c.doFinal(data)
    }

    internal fun tokenFor(path: String, sizeKey: Long): String {
        val (spec, iv) = keySpecAndIvForNumber(sizeKey)
        val c = aesCtrLocal.get()!!
        c.init(Cipher.ENCRYPT_MODE, spec, iv)
        val enc = c.doFinal(path.toByteArray(Charsets.UTF_8))
        val first = Base64.encodeToString(enc, Base64.NO_WRAP or Base64.URL_SAFE)
        return Base64.encodeToString(first.toByteArray(Charsets.US_ASCII), Base64.NO_WRAP or Base64.URL_SAFE)
    }

    // ===================== Domain Pool, Cache & Progressive Streaming =====================

    private fun videoKey(baseUrl: String, md5Id: Long, resId: Int, size: Long): String =
        "$baseUrl|$md5Id|$resId|$size"

    private fun segKey(vKey: String, index: Int): String = "$vKey|$index"

    private fun registerDomainPool(
        primaryBaseUrl: String,
        md5Id: Long,
        resId: Int,
        size: Long,
        bases: List<String>
    ) {
        if (bases.size <= 1) return
        val key = videoKey(primaryBaseUrl, md5Id, resId, size)
        synchronized(domainPoolCache) { domainPoolCache[key] = bases }
    }

    private fun candidateBaseUrlsFor(primaryBaseUrl: String, md5Id: Long, resId: Int, size: Long): List<String> {
        val key = videoKey(primaryBaseUrl, md5Id, resId, size)
        val pool = synchronized(domainPoolCache) { domainPoolCache[key] } ?: return listOf(primaryBaseUrl)
        return hostHealth.orderCandidates(pool)
    }

    private fun refererCandidates(suggested: String): List<String> =
        listOf(suggested, CDN_REFERER_FALLBACK).filter { it.isNotBlank() }.distinct()

    private class CorrectionBox(val value: Mp4Correction?)

    private data class Mp4Correction(val realTotalSize: Long, val mdatInsertOffset: Long? = null)

    private sealed class DetectionResult {
        data class Corrected(val correction: Mp4Correction) : DetectionResult()
        object NoCorrection : DetectionResult()
        object Incomplete : DetectionResult()
    }

    private class PrioritizedTask(
        val priority: Int,
        val seq: Long,
        private val action: () -> Unit
    ) : Runnable, Comparable<PrioritizedTask> {
        override fun run() = action()
        override fun compareTo(other: PrioritizedTask): Int {
            val cmp = priority.compareTo(other.priority)
            return if (cmp != 0) cmp else seq.compareTo(other.seq)
        }
    }

    private fun warmUp(baseUrl: String, md5Id: Long, resId: Int, size: Long, referer: String) {
        try {
            prefetchExecutor.execute(PrioritizedTask(priority = 50, seq = taskSeq.incrementAndGet()) {
                runCatching { correctionFor(baseUrl, md5Id, resId, size, referer, isWarmUp = true) }
            })
        } catch (_: Exception) {
        }
    }

    private fun correctionGet(key: String): CorrectionBox? = synchronized(correctionCache) { correctionCache[key] }

    private fun correctionFor(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        size: Long,
        referer: String,
        isWarmUp: Boolean = false
    ): Mp4Correction? {
        val key = videoKey(baseUrl, md5Id, resId, size)
        correctionGet(key)?.let { return it.value }

        val lock = correctionLocks[key] ?: Any().let { correctionLocks.putIfAbsent(key, it) ?: it }
        return try {
            synchronized(lock) {
                correctionGet(key)?.let { return@synchronized it.value }
                val seg0 = getOrStartSegment(
                    baseUrl, md5Id, resId, size, index = 0, referer = referer,
                    prefetchAhead = if (isWarmUp) 0 else 1
                ) ?: return@synchronized null

                when (val result = detectCorrectTotalSize(size, seg0)) {
                    is DetectionResult.Corrected -> {
                        synchronized(correctionCache) { correctionCache[key] = CorrectionBox(result.correction) }
                        result.correction
                    }
                    DetectionResult.NoCorrection -> {
                        synchronized(correctionCache) { correctionCache[key] = CorrectionBox(null) }
                        null
                    }
                    DetectionResult.Incomplete -> null
                }
            }
        } finally {
            correctionLocks.remove(key, lock)
        }
    }

    private fun expectedLengthFor(serverTotalSize: Long, index: Int): Int {
        val len = minOf(FRAGMENT_SIZE, serverTotalSize - index.toLong() * FRAGMENT_SIZE)
        return if (len <= 0L) 0 else len.toInt()
    }

    private fun getOrStartSegment(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        serverTotalSize: Long,
        index: Int,
        referer: String,
        prefetchAhead: Int
    ): ProgressiveSegment? {
        val expectedLen = expectedLengthFor(serverTotalSize, index)
        if (expectedLen <= 0) return null

        val vKey = videoKey(baseUrl, md5Id, resId, serverTotalSize)
        val key = segKey(vKey, index)

        if (prefetchAhead > 0) {
            val prevKey = activeVideoKey
            val prevIdx = activeSegIndex
            activeVideoKey = vKey
            activeSegIndex = index
            if (prevKey != null && (prevKey != vKey || kotlin.math.abs(index - prevIdx) > 2)) {
                cancelStalePrefetches(vKey, index, prefetchAhead)
            }
        }

        val seg = segmentCache.get(key)?.let { ProgressiveSegment.completed(it) } ?: run {
            startDownloadIfAbsent(
                baseUrl, md5Id, resId, serverTotalSize, index, referer, vKey, key, expectedLen,
                priority = 0, isPrefetch = false
            )
        }

        if (prefetchAhead > 0 && serverTotalSize > 0L) {
            val last = ((serverTotalSize - 1L) / FRAGMENT_SIZE).toInt()
            for (offset in 1..prefetchAhead) {
                val targetIdx = index + offset
                if (targetIdx > last) break
                val k = segKey(vKey, targetIdx)
                if (segmentCache.contains(k) || inflight.containsKey(k)) continue
                val pLen = expectedLengthFor(serverTotalSize, targetIdx)
                if (pLen <= 0) continue
                startDownloadIfAbsent(
                    baseUrl, md5Id, resId, serverTotalSize, targetIdx, referer, vKey, k, pLen,
                    priority = 10 + offset, isPrefetch = true
                )
            }
        }
        return seg
    }

    private fun cancelStalePrefetches(newVKey: String, newIdx: Int, ahead: Int) {
        val prefix = "$newVKey|"
        for ((k, seg) in inflight) {
            if (seg.isUrgent || !seg.isPrefetch) continue
            val isStale = if (!k.startsWith(prefix)) {
                true
            } else {
                val segIdx = k.substring(prefix.length).toIntOrNull()
                segIdx == null || segIdx < newIdx || segIdx > newIdx + ahead + 1
            }
            if (isStale) seg.activeCall?.cancel()
        }
    }

    private fun startDownloadIfAbsent(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        serverTotalSize: Long,
        index: Int,
        referer: String,
        vKey: String,
        key: String,
        expectedLen: Int,
        priority: Int,
        isPrefetch: Boolean
    ): ProgressiveSegment {
        inflight[key]?.let { existing ->
            if (!isPrefetch) existing.promoteToUrgent()
            return existing
        }
        val newSeg = ProgressiveSegment(expectedLen, isPrefetch = isPrefetch)
        val prev = inflight.putIfAbsent(key, newSeg)
        if (prev != null) {
            if (!isPrefetch) prev.promoteToUrgent()
            return prev
        }

        val action: () -> Unit = {
            try {
                val cached = segmentCache.get(key)
                if (cached != null) {
                    newSeg.publish(cached, 0, cached.size, 0)
                    newSeg.markComplete()
                } else if (isPrefetch && !newSeg.isUrgent && isStalePrefetch(vKey, index)) {
                    newSeg.markFailed()
                } else {
                    downloadSegmentProgressive(baseUrl, md5Id, resId, serverTotalSize, index, referer, vKey, key, newSeg)
                }
            } finally {
                inflight.remove(key, newSeg)
            }
        }

        if (!isPrefetch) {
            try {
                urgentExecutor.execute(action)
            } catch (_: Exception) {
                inflight.remove(key, newSeg)
                newSeg.markFailed()
            }
        } else {
            try {
                prefetchExecutor.execute(PrioritizedTask(priority, taskSeq.incrementAndGet(), action))
            } catch (_: Exception) {
                inflight.remove(key, newSeg)
                newSeg.markFailed()
            }
        }
        return newSeg
    }

    private fun isStalePrefetch(vKey: String, targetIdx: Int): Boolean {
        val curKey = activeVideoKey ?: return false
        if (curKey != vKey) return true
        val curIdx = activeSegIndex
        if (curIdx < 0) return false
        return targetIdx < curIdx || targetIdx > curIdx + adaptivePrefetch.currentAhead() + 1
    }

    private enum class StreamOutcome { OK, RETRYABLE_ERROR, RATE_LIMITED, PERMANENT_ERROR, ABORTED_STALE }

    private fun downloadSegmentProgressive(
        baseUrl: String,
        md5Id: Long,
        resId: Int,
        serverTotalSize: Long,
        index: Int,
        referer: String,
        vKey: String,
        key: String,
        target: ProgressiveSegment
    ) {
        val expectedLen = target.expectedLen
        val path = "/mp4/$md5Id/$resId/$serverTotalSize/$FRAGMENT_SIZE/$index"
        val token = tokenFor(path, serverTotalSize)
        val candidates = candidateBaseUrlsFor(baseUrl, md5Id, resId, serverTotalSize)
        val maxAttempts = maxOf(3, candidates.size)

        repeat(maxAttempts) { attempt ->
            if (target.isPrefetch && !target.isUrgent && isStalePrefetch(vKey, index)) {
                target.markFailed()
                return
            }
            val candidateBase = candidates[attempt % candidates.size]
            val segUrl = "$candidateBase/sora/$serverTotalSize/$token"
            val knownRef = cdnRefererOk[candidateBase]
            val refs = if (knownRef != null) listOf(knownRef) else refererCandidates(referer)
            var outcome = StreamOutcome.RETRYABLE_ERROR

            for (ref in refs) {
                val startedMs = System.currentTimeMillis()
                outcome = streamSegmentOnce(segUrl, index, expectedLen, ref, target)
                val elapsedMs = System.currentTimeMillis() - startedMs
                if (outcome == StreamOutcome.OK && target.markComplete()) {
                    cdnRefererOk[candidateBase] = ref
                    hostHealth.recordSuccess(candidateBase, elapsedMs)
                    adaptivePrefetch.recordTransfer(expectedLen.toLong(), elapsedMs)
                    segmentCache.put(key, target.data)
                    return
                }
                if (outcome == StreamOutcome.ABORTED_STALE || Thread.currentThread().isInterrupted) {
                    target.markFailed()
                    return
                }
                // Try next Referer candidate on 403
                if (outcome != StreamOutcome.PERMANENT_ERROR) break
            }

            hostHealth.recordFailure(candidateBase)
            if (outcome == StreamOutcome.PERMANENT_ERROR && attempt + 1 >= candidates.size) {
                target.markFailed()
                return
            }
            if (attempt < maxAttempts - 1) {
                val hasFreshHost = attempt + 1 < candidates.size
                val delayMs = when {
                    hasFreshHost -> 0L
                    outcome == StreamOutcome.RATE_LIMITED -> 250L * (attempt + 1)
                    else -> 120L * (attempt + 1)
                }
                if (delayMs > 0L) {
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        target.markFailed()
                        return
                    }
                }
            }
        }
        target.markFailed()
    }

    private fun streamSegmentOnce(
        segUrl: String,
        index: Int,
        expectedLen: Int,
        referer: String,
        target: ProgressiveSegment
    ): StreamOutcome {
        return try {
            val req = Request.Builder()
                .url(segUrl)
                .header("Referer", referer)
                .header("User-Agent", UA)
                .header("Accept-Encoding", "identity")
                .build()
            val call = client.newCall(req)
            target.activeCall = call
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return when (resp.code) {
                            429, 503 -> StreamOutcome.RATE_LIMITED
                            403, 404, 410 -> StreamOutcome.PERMANENT_ERROR
                            else -> StreamOutcome.RETRYABLE_ERROR
                        }
                    }
                    val body = resp.body ?: return StreamOutcome.RETRYABLE_ERROR
                    val declaredLen = body.contentLength()
                    if (declaredLen >= 0L && declaredLen != expectedLen.toLong()) {
                        return StreamOutcome.RETRYABLE_ERROR
                    }
                    val input = body.byteStream()
                    var totalRead = 0
                    var scratchBuf: ByteArray? = null
                    while (true) {
                        if (target.isPrefetch && !target.isUrgent && call.isCanceled()) {
                            return StreamOutcome.ABORTED_STALE
                        }
                        val avail = target.availableBytes
                        if (totalRead >= avail) {
                            val maxChunk = minOf(STREAM_READ_BUF_BYTES, expectedLen - totalRead)
                            if (maxChunk <= 0) {
                                if (input.read() != -1) return StreamOutcome.RETRYABLE_ERROR
                                break
                            }
                            val n = input.read(target.data, totalRead, maxChunk)
                            if (n == -1) break
                            totalRead += n
                            target.advancePublished(totalRead)
                        } else {
                            val buf = scratchBuf ?: ByteArray(STREAM_READ_BUF_BYTES).also { scratchBuf = it }
                            val n = input.read(buf, 0, minOf(buf.size, avail - totalRead))
                            if (n == -1) break
                            totalRead += n
                        }
                    }
                    if (totalRead == expectedLen) StreamOutcome.OK else StreamOutcome.RETRYABLE_ERROR
                }
            } finally {
                if (target.activeCall === call) target.activeCall = null
            }
        } catch (e: Exception) {
            if (target.isPrefetch && !target.isUrgent && e is IOException) {
                return StreamOutcome.ABORTED_STALE
            }
            Log.e(TAG, "segment $index ERR ${e.javaClass.simpleName}: ${e.message}")
            StreamOutcome.RETRYABLE_ERROR
        }
    }

    // ===================== Incremental MP4 header detection =====================

    private fun readBE32(data: ByteArray, off: Int): Long =
        ((data[off].toLong() and 0xFF) shl 24) or
            ((data[off + 1].toLong() and 0xFF) shl 16) or
            ((data[off + 2].toLong() and 0xFF) shl 8) or
            (data[off + 3].toLong() and 0xFF)

    private fun readBE64(data: ByteArray, off: Int): Long =
        (readBE32(data, off) shl 32) or readBE32(data, off + 4)

    private fun boxTypeEquals(data: ByteArray, off: Int, expected: String): Boolean =
        data[off].toInt().toChar() == expected[0] &&
            data[off + 1].toInt().toChar() == expected[1] &&
            data[off + 2].toInt().toChar() == expected[2] &&
            data[off + 3].toInt().toChar() == expected[3]

    private fun isPrintableBoxType(data: ByteArray, off: Int): Boolean {
        for (i in 0 until 4) {
            if ((data[off + i].toInt() and 0xFF) !in 0x20..0x7E) return false
        }
        return true
    }

    private fun buildMdatHeaderBytes(mdatBoxSize: Long): ByteArray = byteArrayOf(
        ((mdatBoxSize ushr 24) and 0xFF).toByte(),
        ((mdatBoxSize ushr 16) and 0xFF).toByte(),
        ((mdatBoxSize ushr 8) and 0xFF).toByte(),
        (mdatBoxSize and 0xFF).toByte(),
        0x6D, 0x64, 0x61, 0x74
    )

    private fun detectCorrectTotalSize(declaredTotalSize: Long, seg0: ProgressiveSegment): DetectionResult {
        return try {
            val firstAvail = seg0.awaitAtLeast(minOf(32, seg0.expectedLen))
            if (firstAvail < 32) {
                return if (seg0.isFailed) DetectionResult.Incomplete else DetectionResult.NoCorrection
            }
            val data = seg0.data
            if (!boxTypeEquals(data, 4, "ftyp")) return DetectionResult.NoCorrection
            val ftypSize = readBE32(data, 0)
            if (ftypSize < 8L || ftypSize > seg0.expectedLen.toLong()) return DetectionResult.NoCorrection

            var offset = ftypSize.toInt()
            var mdatHeaderOffset = -1L
            var mdatDeclaredSize = -1L
            var mdatHasLargeSize = false

            while (offset + 8 <= seg0.expectedLen) {
                val avail = seg0.awaitAtLeast(offset + 8)
                if (avail < offset + 8) {
                    return if (seg0.isFailed) DetectionResult.Incomplete else DetectionResult.NoCorrection
                }
                val boxSize32 = readBE32(data, offset)
                if (boxTypeEquals(data, offset + 4, "mdat")) {
                    mdatHeaderOffset = offset.toLong()
                    if (boxSize32 == 0L) return DetectionResult.NoCorrection
                    if (boxSize32 == 1L) {
                        if (offset + 16 > seg0.expectedLen) return DetectionResult.NoCorrection
                        if (seg0.awaitAtLeast(offset + 16) < offset + 16) {
                            return if (seg0.isFailed) DetectionResult.Incomplete else DetectionResult.NoCorrection
                        }
                        mdatDeclaredSize = readBE64(data, offset + 8)
                        mdatHasLargeSize = true
                    } else {
                        mdatDeclaredSize = boxSize32
                    }
                    break
                }
                if (boxSize32 <= 0L || boxSize32 == 1L) break
                val nextOffset = offset.toLong() + boxSize32
                if (nextOffset > declaredTotalSize || nextOffset > Int.MAX_VALUE.toLong()) break
                offset += boxSize32.toInt()
            }

            val minValid = if (mdatHasLargeSize) 16L else 8L
            if (mdatHeaderOffset < 0L || mdatDeclaredSize in 0L..minValid) {
                val moovStart = ftypSize.toInt() + 8
                if (offset <= moovStart) return DetectionResult.NoCorrection
                val moovAvail = seg0.awaitAtLeast(minOf(offset, seg0.expectedLen))
                if (moovAvail < minOf(offset, seg0.expectedLen) && seg0.isFailed) {
                    return DetectionResult.Incomplete
                }
                val earliest = findEarliestChunkOffsetInMoov(data, moovStart, minOf(offset, moovAvail))
                    ?: return DetectionResult.NoCorrection
                if (earliest - offset.toLong() != 8L) return DetectionResult.NoCorrection
                return DetectionResult.Corrected(Mp4Correction(declaredTotalSize + 8L, offset.toLong()))
            }

            val realTotal = mdatHeaderOffset + mdatDeclaredSize
            if (realTotal <= declaredTotalSize || realTotal - declaredTotalSize > MAX_PLAUSIBLE_EXTRA_BYTES) {
                return DetectionResult.NoCorrection
            }
            DetectionResult.Corrected(Mp4Correction(realTotal))
        } catch (e: InterruptedIOException) {
            throw e
        } catch (_: Exception) {
            DetectionResult.NoCorrection
        }
    }

    private fun findEarliestChunkOffsetInMoov(seg0: ByteArray, moovStart: Int, moovEnd: Int): Long? {
        val safeEnd = minOf(moovEnd, seg0.size)
        var minOffset: Long? = null

        fun scan(start: Int, end: Int) {
            var pos = start
            while (pos + 8 <= end) {
                val boxSize = readBE32(seg0, pos)
                val nextEnd = pos.toLong() + boxSize
                if (boxSize < 8L || nextEnd > end.toLong()) return
                if (!isPrintableBoxType(seg0, pos + 4)) return
                val type = String(seg0, pos + 4, 4, Charsets.US_ASCII)
                when {
                    type == "stco" && pos + 20 <= safeEnd -> {
                        if (readBE32(seg0, pos + 12) > 0L) {
                            val e = readBE32(seg0, pos + 16)
                            if (e > 0L) minOffset = minOffset?.let { minOf(it, e) } ?: e
                        }
                    }
                    type == "co64" && pos + 24 <= safeEnd -> {
                        if (readBE32(seg0, pos + 12) > 0L) {
                            val e = readBE64(seg0, pos + 16)
                            if (e > 0L) minOffset = minOffset?.let { minOf(it, e) } ?: e
                        }
                    }
                    type in CONTAINER_TYPES -> scan(pos + 8, nextEnd.toInt())
                }
                pos = nextEnd.toInt()
            }
        }

        scan(moovStart, safeEnd)
        return minOffset
    }

    // ===================== OkHttp Relay Interceptor =====================

    private data class ServeRange(val start: Long, val end: Long, val partial: Boolean)

    private fun serve(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.host.equals(RELAY_HOST, ignoreCase = true)) {
            return chain.proceed(request)
        }
        val baseUrl = request.url.queryParameter("base") ?: return errorResponse(request, 500, "missing base")
        val md5Id = request.url.queryParameter("md5")?.toLongOrNull() ?: return errorResponse(request, 500, "missing md5")
        val resId = request.url.queryParameter("res")?.toIntOrNull() ?: return errorResponse(request, 500, "missing res")
        val declared = request.url.queryParameter("size")?.toLongOrNull() ?: return errorResponse(request, 500, "missing size")
        if (declared <= 0L) return errorResponse(request, 500, "bad size")

        val referer = request.url.queryParameter("ref") ?: CDN_REFERER_FALLBACK
        val correction = correctionFor(baseUrl, md5Id, resId, declared, referer)
        val effectiveSize = correction?.realTotalSize ?: declared
        if (effectiveSize <= 0L) {
            return errorResponse(request, 416, "range not satisfiable", mapOf("Content-Range" to "bytes */0"))
        }

        if (request.method.equals("HEAD", ignoreCase = true)) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Accept-Ranges", "bytes")
                .header("Content-Length", effectiveSize.toString())
                .body("".toResponseBody("video/mp4".toMediaTypeOrNull()))
                .build()
        }

        val rangeHeader = request.header("Range")
        val range = parseRange(rangeHeader, effectiveSize)
            ?: return errorResponse(
                request, 416, "range not satisfiable",
                mapOf("Content-Range" to "bytes */$effectiveSize", "Accept-Ranges" to "bytes")
            )

        val src = SegmentSource(
            baseUrl, md5Id, resId, declared, effectiveSize,
            range.start, range.end, referer, correction?.mdatInsertOffset
        )
        val contentLength = (range.end - range.start) + 1L
        val buffered = src.buffer()
        val body = object : ResponseBody() {
            override fun contentType() = "video/mp4".toMediaTypeOrNull()
            override fun contentLength() = contentLength
            override fun source() = buffered
        }

        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .header("Accept-Ranges", "bytes")
            .header("Content-Length", contentLength.toString())
            .body(body)

        return if (range.partial) {
            builder.header("Content-Range", "bytes ${range.start}-${range.end}/$effectiveSize")
                .code(206).message("Partial Content").build()
        } else {
            builder.code(200).message("OK").build()
        }
    }

    private fun parseRange(header: String?, totalSize: Long): ServeRange? {
        if (totalSize <= 0L) return null
        val full = ServeRange(0L, totalSize - 1, false)
        if (header.isNullOrBlank()) return full
        val m = RANGE_REGEX.find(header) ?: return full
        val from = m.groupValues[1]
        val to = m.groupValues[2]
        if (from.isEmpty() && to.isEmpty()) return full
        if (from.isEmpty()) {
            val tail = to.toLongOrNull() ?: return full
            if (tail <= 0L) return null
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

    private class SegmentSource(
        private val baseUrl: String,
        private val md5Id: Long,
        private val resId: Int,
        private val serverTotalSize: Long,
        private val virtualTotalSize: Long,
        startByte: Long,
        private val endByteInclusive: Long,
        private val referer: String,
        private val mdatInsertOffset: Long? = null
    ) : Source {
        private var currentPos = startByte
        private var activeSeg: ProgressiveSegment? = null
        private var activeSegIndex = -1
        private var activeSegOffset = 0
        private var activeSegLimit = 0
        private var cachedMdatHeader: ByteArray? = null

        private fun virtualToServer(virtualOffset: Long): Long {
            val insertAt = mdatInsertOffset ?: return virtualOffset
            return if (virtualOffset >= insertAt + 8L) virtualOffset - 8L else virtualOffset
        }

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (currentPos > endByteInclusive || byteCount <= 0L) return -1L
            val insertAt = mdatInsertOffset
            if (insertAt != null && currentPos in insertAt until (insertAt + 8L)) {
                val hdr = cachedMdatHeader ?: buildMdatHeaderBytes(virtualTotalSize - insertAt)
                    .also { cachedMdatHeader = it }
                val localOffset = (currentPos - insertAt).toInt()
                val toWrite = minOf(byteCount, endByteInclusive - currentPos + 1L, (hdr.size - localOffset).toLong()).toInt()
                if (toWrite <= 0) return -1L
                sink.write(hdr, localOffset, toWrite)
                currentPos += toWrite
                return toWrite.toLong()
            }

            val serverPos = virtualToServer(currentPos)
            val segIndex = (serverPos / FRAGMENT_SIZE).toInt()
            val segStart = segIndex.toLong() * FRAGMENT_SIZE
            val posInSeg = (serverPos - segStart).toInt()

            var seg = activeSeg
            if (seg == null || segIndex != activeSegIndex || posInSeg != activeSegOffset || activeSegOffset >= activeSegLimit) {
                seg = getOrStartSegment(
                    baseUrl, md5Id, resId, serverTotalSize, segIndex, referer,
                    prefetchAhead = adaptivePrefetch.currentAhead()
                ) ?: return -1L
                activeSeg = seg
                activeSegIndex = segIndex
                activeSegOffset = posInSeg
                activeSegLimit = if (insertAt != null && currentPos < insertAt) {
                    minOf(seg.expectedLen, (insertAt - segStart).toInt())
                } else {
                    seg.expectedLen
                }
            }

            if (activeSegOffset >= activeSegLimit) return -1L
            val avail = seg.awaitMoreThan(activeSegOffset, SEGMENT_WAIT_TIMEOUT_MS)
            val readableEnd = minOf(avail, activeSegLimit)
            if (readableEnd <= activeSegOffset) {
                if (seg.isFailed) throw IOException("Abyss: tải segment $segIndex thất bại")
                throw IOException("Abyss: hết thời gian chờ segment $segIndex")
            }

            val toWrite = minOf(byteCount, endByteInclusive - currentPos + 1L, (readableEnd - activeSegOffset).toLong()).toInt()
            if (toWrite <= 0) return -1L
            sink.write(seg.data, activeSegOffset, toWrite)
            activeSegOffset += toWrite
            currentPos += toWrite

            if (activeSegOffset >= seg.expectedLen) {
                activeSeg = null
                activeSegIndex = -1
            }
            return toWrite.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {
            activeSeg = null
            activeSegIndex = -1
            cachedMdatHeader = null
        }
    }

    // ===================== Supporting pure-Kotlin primitives =====================

    private class ByteLruCache(private val maxBytes: Long) {
        private val map = LinkedHashMap<String, ByteArray>(32, 0.75f, true)
        private var bytes = 0L

        @Synchronized fun get(key: String): ByteArray? = map[key]
        @Synchronized fun contains(key: String): Boolean = map.containsKey(key)
        @Synchronized fun put(key: String, value: ByteArray) {
            map.put(key, value)?.let { bytes -= it.size }
            bytes += value.size
            val iter = map.entries.iterator()
            while (bytes > maxBytes && map.size > 1 && iter.hasNext()) {
                val e = iter.next()
                if (e.key == key) continue
                bytes -= e.value.size
                iter.remove()
            }
        }
    }

    private class ProgressiveSegment private constructor(
        val data: ByteArray,
        initialPublished: Int,
        initialComplete: Boolean,
        @Volatile var isPrefetch: Boolean = false
    ) {
        val expectedLen: Int = data.size
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val lock = Object()

        @Volatile private var publishedLen: Int = initialPublished
        @Volatile private var complete: Boolean = initialComplete
        @Volatile private var failed: Boolean = false
        @Volatile var isUrgent: Boolean = !isPrefetch
        @Volatile var activeCall: Call? = null

        constructor(expectedLen: Int, isPrefetch: Boolean = false) :
            this(ByteArray(expectedLen), 0, false, isPrefetch)

        companion object {
            fun completed(bytes: ByteArray): ProgressiveSegment =
                ProgressiveSegment(bytes, bytes.size, true, isPrefetch = false)
        }

        val isFailed: Boolean get() = failed
        val availableBytes: Int get() = publishedLen

        fun promoteToUrgent() {
            isUrgent = true
            isPrefetch = false
        }

        fun advancePublished(newEnd: Int) {
            val clamped = minOf(newEnd, expectedLen)
            if (clamped <= publishedLen) return
            synchronized(lock) {
                if (complete || failed || clamped <= publishedLen) return
                publishedLen = clamped
                lock.notifyAll()
            }
        }

        fun publish(src: ByteArray, srcOffset: Int, count: Int, streamOffset: Int) {
            if (count <= 0) return
            val clampedEnd = minOf(streamOffset + count, expectedLen)
            if (clampedEnd <= publishedLen) return
            synchronized(lock) {
                if (complete || failed) return
                val cur = publishedLen
                if (clampedEnd <= cur) return
                val copyStartStream = maxOf(streamOffset, cur)
                System.arraycopy(src, srcOffset + (copyStartStream - streamOffset), data, copyStartStream, clampedEnd - copyStartStream)
                publishedLen = clampedEnd
                lock.notifyAll()
            }
        }

        fun markComplete(): Boolean = synchronized(lock) {
            if (failed || publishedLen != expectedLen) return@synchronized false
            complete = true
            activeCall = null
            lock.notifyAll()
            true
        }

        fun markFailed() = synchronized(lock) {
            if (complete) return@synchronized
            failed = true
            activeCall = null
            lock.notifyAll()
        }

        fun awaitAtLeast(targetBytes: Int, timeoutMs: Long = SEGMENT_WAIT_TIMEOUT_MS): Int {
            val goal = targetBytes.coerceIn(0, expectedLen)
            if (publishedLen >= goal || complete || failed) return publishedLen
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (publishedLen < goal && !complete && !failed) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Abyss segment wait interrupted")
                    }
                }
                return publishedLen
            }
        }

        fun awaitMoreThan(pos: Int, timeoutMs: Long = SEGMENT_WAIT_TIMEOUT_MS): Int {
            if (pos >= expectedLen) return expectedLen
            if (publishedLen > pos || complete || failed) return publishedLen
            return awaitAtLeast(pos + 1, timeoutMs)
        }
    }

    private class AdaptivePrefetchController(
        private val minAhead: Int = 2,
        private val defaultAhead: Int = 4,
        private val maxAhead: Int = 6
    ) {
        @Volatile private var ewmaBytesPerSec: Double = 0.0

        @Synchronized
        fun recordTransfer(bytes: Long, durationMs: Long) {
            if (bytes <= 0L || durationMs <= 0L) return
            val sample = (bytes.toDouble() * 1000.0) / durationMs.toDouble()
            ewmaBytesPerSec = if (ewmaBytesPerSec <= 0.0) sample else ewmaBytesPerSec * 0.65 + sample * 0.35
        }

        fun currentAhead(): Int {
            val bps = ewmaBytesPerSec
            return when {
                bps <= 0.0 -> defaultAhead
                bps < 1_500_000.0 -> minAhead
                bps < 4_000_000.0 -> defaultAhead
                else -> maxAhead
            }
        }
    }

    private class HostHealthTracker {
        private class Stats(
            @Volatile var consecutiveFailures: Int = 0,
            @Volatile var lastFailureMs: Long = 0L,
            @Volatile var ewmaMs: Double = 0.0
        )

        private val statsMap = ConcurrentHashMap<String, Stats>()
        private val failureCooldownMs = 30_000L

        private fun statsFor(baseUrl: String): Stats =
            statsMap[baseUrl] ?: Stats().let { statsMap.putIfAbsent(baseUrl, it) ?: it }

        fun recordSuccess(baseUrl: String, durationMs: Long) {
            val s = statsFor(baseUrl)
            s.consecutiveFailures = 0
            if (durationMs > 0L) {
                val prev = s.ewmaMs
                s.ewmaMs = if (prev <= 0.0) durationMs.toDouble() else prev * 0.7 + durationMs.toDouble() * 0.3
            }
        }

        fun recordFailure(baseUrl: String, nowMs: Long = System.currentTimeMillis()) {
            val s = statsFor(baseUrl)
            s.consecutiveFailures = minOf(s.consecutiveFailures + 1, 10)
            s.lastFailureMs = nowMs
        }

        fun orderCandidates(candidates: List<String>, nowMs: Long = System.currentTimeMillis()): List<String> {
            if (candidates.size <= 1) return candidates
            return candidates.withIndex().sortedWith(
                compareBy<IndexedValue<String>> { (_, url) ->
                    val s = statsMap[url]
                    if (s != null && s.consecutiveFailures > 0 && nowMs - s.lastFailureMs < failureCooldownMs) {
                        s.consecutiveFailures
                    } else 0
                }.thenBy { (_, url) ->
                    val s = statsMap[url]
                    if (s != null && s.ewmaMs > 0.0) s.ewmaMs else 1_000_000.0
                }.thenBy { (idx, _) -> idx }
            ).map { it.value }
        }
    }
}
