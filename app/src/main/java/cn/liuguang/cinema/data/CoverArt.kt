package cn.liuguang.cinema.data

import android.content.Context
import cn.liuguang.cinema.DoubanMetadata
import cn.liuguang.cinema.RecommendationSettings
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okio.Path.Companion.toOkioPath
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * High-throughput poster loader and automatic Douban cover backfill.
 * Configures Coil's SingletonImageLoader with browser UA, domain-aware Referer,
 * HTTP 403/418 no-Referer fallback, public-web SSRF guard, and 160 MiB disk cache.
 */
object CoverArt {
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Mobile Safari/537.36"
    private const val INTERNAL_PUBLIC_ONLY = "X-LG-Public-Only"
    private const val CACHE_KEY = "cover.douban.cache"
    private const val MAX_CACHE_ENTRIES = 360
    private const val POSITIVE_TTL_MS = 14L * 24 * 3600 * 1000
    private const val NEGATIVE_TTL_MS = 4L * 3600 * 1000

    private val installed = AtomicBoolean(false)
    private val memory = ConcurrentHashMap<String, CacheEntry>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val failedUrls = ConcurrentHashMap<String, Long>()
    private val doubanGate = Semaphore(3)
    private val nextDoubanAt = AtomicLong(0L)
    @Volatile private var diskLoaded = false

    private data class CacheEntry(val url: String, val expiresAt: Long)

    internal data class ParsedCover(
        val url: String,
        val referer: String? = null,
        val userAgent: String? = null
    )

    private val headerMarkers = listOf("@Referer=", "@User-Agent=", "@Headers=", "@Cookie=", "@Origin=")

    private fun hostMatches(host: String, domain: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h == domain || h.endsWith(".$domain")
    }

    internal fun resolveReferer(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val host = parsed.host
        return when {
            hostMatches(host, "douban.com") || hostMatches(host, "doubanio.com") -> "https://movie.douban.com/"
            hostMatches(host, "baidu.com") || hostMatches(host, "bdstatic.com") -> "https://www.baidu.com/"
            hostMatches(host, "qpic.cn") || hostMatches(host, "gtimg.com") -> "https://v.qq.com/"
            hostMatches(host, "hdslb.com") || hostMatches(host, "biliimg.com") -> "https://www.bilibili.com/"
            hostMatches(host, "sinaimg.cn") -> "https://weibo.com/"
            hostMatches(host, "iqiyipic.com") -> "https://www.iqiyi.com/"
            hostMatches(host, "ykimg.com") -> "https://www.youku.com/"
            hostMatches(host, "mgtv.com") -> "https://www.mgtv.com/"
            hostMatches(host, "126.net") || hostMatches(host, "163.com") -> "https://music.163.com/"
            hostMatches(host, "xhscdn.com") -> "https://www.xiaohongshu.com/"
            hostMatches(host, "tmdb.org") || hostMatches(host, "themoviedb.org") ||
                hostMatches(host, "byteimg.com") || hostMatches(host, "pstatp.com") ||
                hostMatches(host, "douyinpic.com") -> null
            else -> "${parsed.scheme}://${parsed.host}/"
        }
    }

    internal fun upgradeDoubanUrl(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val prefixed = when {
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("http://", true) -> "https://${clean.substring(7)}"
            else -> clean
        }
        return if (prefixed.contains("doubanio.com", true)) {
            prefixed.replace("/s_ratio_poster/", "/m_ratio_poster/", true)
        } else prefixed
    }

    internal fun parse(raw: String): ParsedCover {
        var value = raw.trim()
        if (value.isEmpty()) return ParsedCover("")
        if (value.startsWith("//")) value = "https:$value"
        if (value.contains("&amp;", true)) value = value.replace("&amp;", "&", true)

        var inlineReferer: String? = null
        var inlineUa: String? = null
        val firstMarker = headerMarkers.map { marker -> value.indexOf(marker, ignoreCase = true) }
            .filter { it > 8 }.minOrNull()
        if (firstMarker != null) {
            val suffix = value.substring(firstMarker)
            value = value.substring(0, firstMarker).trim()
            Regex("""(?i)@Referer=([^@]+)""").find(suffix)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.web() }?.let { inlineReferer = it }
            Regex("""(?i)@User-Agent=([^@]+)""").find(suffix)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.length in 3..256 && it.none(Char::isISOControl) }?.let { inlineUa = it }
            Regex("""(?i)@Headers=(\{[^@]+\})""").find(suffix)?.groupValues?.get(1)?.let { blob ->
                runCatching { JSONObject(blob) }.getOrNull()?.let { obj ->
                    obj.keys().asSequence().forEach { k ->
                        val v = obj.optString(k).trim()
                        if (k.equals("Referer", true) && v.web()) inlineReferer = v
                        if (k.equals("User-Agent", true) && v.length in 3..256 && v.none(Char::isISOControl)) inlineUa = v
                    }
                }
            }
        }

        val http = value.toHttpUrlOrNull()
        if (http != null) {
            var nested: String? = null
            if (http.host.equals("www.wogg.net", true) && http.encodedPath.equals("/db.php", true)) {
                nested = http.queryParameter("url")
            } else if (hostMatches(http.host, "baidu.com")) {
                val rawSrc = http.queryParameter("src")
                if (!rawSrc.isNullOrBlank()) {
                    nested = runCatching { URLDecoder.decode(rawSrc, "UTF-8") }.getOrDefault(rawSrc)
                }
            }
            if (!nested.isNullOrBlank() && Net.isPublicEndpoint(nested)) {
                value = nested
            }
        }
        return ParsedCover(value, inlineReferer, inlineUa)
    }

    fun normalizeUrl(raw: String): String = parse(raw).url

    fun isKnownFailed(url: String): Boolean {
        val until = failedUrls[url] ?: return false
        if (until > System.currentTimeMillis()) return true
        failedUrls.remove(url, until)
        return false
    }

    fun markFailed(url: String) {
        if (url.isBlank()) return
        if (failedUrls.size >= 512) failedUrls.clear()
        failedUrls[url] = System.currentTimeMillis() + 30_000L
    }

    private val imageClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(Net.lookup)
            .addInterceptor(coverInterceptor())
            .build()
    }

    private fun coverInterceptor(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        val publicOnly = original.header(INTERNAL_PUBLIC_ONLY) == "1"
        val explicitReferer = original.header("Referer")
        val explicitUa = original.header("User-Agent")

        var currentUrl = original.url
        var suppressReferer = false
        var upgradedHttps = false

        for (hop in 0..6) {
            if (publicOnly && !Net.publicEndpoint(currentUrl)) throw IOException("封面地址未通过公网安全校验")
            val referer = if (suppressReferer) null else explicitReferer ?: resolveReferer(currentUrl.toString())
            val req = original.newBuilder()
                .url(currentUrl)
                .removeHeader(INTERNAL_PUBLIC_ONLY)
                .header("User-Agent", explicitUa ?: BROWSER_UA)
                .header("Accept", "image/webp,image/jpeg,image/png,image/gif,image/*;q=0.8")
                .apply {
                    if (referer != null) header("Referer", referer) else removeHeader("Referer")
                }
                .build()

            val response: Response = try {
                chain.proceed(req)
            } catch (ex: IOException) {
                if (!upgradedHttps && currentUrl.scheme == "http" && currentUrl.port == 80) {
                    upgradedHttps = true
                    currentUrl = currentUrl.newBuilder().scheme("https").port(443).build()
                    continue
                }
                throw ex
            }

            if (response.code in setOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                val next = location?.let(currentUrl::resolve)
                    ?: throw IOException("图片重定向地址无效")
                if (next.scheme !in setOf("http", "https") || next.username.isNotEmpty() || next.password.isNotEmpty())
                    throw IOException("图片重定向地址无效")
                if (publicOnly && !Net.publicEndpoint(next)) throw IOException("图片重定向超出公网范围")
                currentUrl = next
                continue
            }

            if (response.code in setOf(400, 401, 403, 418) && !suppressReferer && referer != null) {
                response.close()
                suppressReferer = true
                continue
            }

            if (!response.isSuccessful && !upgradedHttps && currentUrl.scheme == "http" && currentUrl.port == 80 &&
                response.code in setOf(403, 404, 418, 500, 502, 503, 504)) {
                response.close()
                upgradedHttps = true
                currentUrl = currentUrl.newBuilder().scheme("https").port(443).build()
                continue
            }

            return@Interceptor response
        }
        throw IOException("图片重定向次数过多")
    }

    fun installImageLoader(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        SingletonImageLoader.setSafe { ctx ->
            ImageLoader.Builder(ctx)
                .components { add(OkHttpNetworkFetcherFactory(callFactory = { imageClient })) }
                .memoryCache { MemoryCache.Builder().maxSizePercent(ctx, 0.25).build() }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(app.cacheDir, "image_cache").toOkioPath())
                        .maxSizeBytes(160L * 1024 * 1024)
                        .build()
                }
                .crossfade(120)
                .build()
        }
    }

    /** Builds a Coil ImageRequest with normalized URL, inline header preservation, and SSRF tagging. */
    fun request(context: Context, raw: String, publicOnly: Boolean): ImageRequest? {
        val parsed = parse(raw)
        val url = parsed.url
        if (url.isBlank()) return null
        if (publicOnly && !Net.isPublicEndpoint(url)) return null
        if (!url.web() && !url.startsWith("content://") && !url.startsWith("file:///android_asset/")) return null

        val headers = NetworkHeaders.Builder().apply {
            if (publicOnly) this[INTERNAL_PUBLIC_ONLY] = "1"
            parsed.referer?.let { this["Referer"] = it }
            parsed.userAgent?.let { this["User-Agent"] = it }
        }.build()

        return ImageRequest.Builder(context)
            .data(url)
            .httpHeaders(headers)
            .memoryCacheKey(if (publicOnly) "pub:$url" else url)
            .diskCacheKey(url)
            .build()
    }

    private val noiseSuffix = Regex(
        """(?i)(?:[\[\(（【].*?[\]\)）】]|(?:HD|BD|TC|TS|CAM|4K|1080P|720P|蓝光|超清|高清|标清|抢先版|未删减|完整版|国语|粤语|中字|中英双字|双语|更新至.*|第[0-9一二三四五六七八九十百]+集.*|全[0-9]+集.*|完结.*|先导.*))"""
    )

    internal fun cleanTitle(raw: String): String {
        var title = raw.trim()
        if (title.isEmpty()) return ""
        title = noiseSuffix.replace(title, " ").replace(Regex("""\s+"""), " ").trim()
        return title.trim('-', '_', ':', '：', '|', '/', '·', ' ')
    }

    internal fun eligible(film: Film): Boolean {
        val site = film.site.lowercase()
        if (site.isBlank() || site == "local" || site == "bili" || site == "widget" || site == "douban" ||
            site.startsWith("server:") || site.startsWith("ephemeral:")) return false
        if (film.subtitle.contains("直播") || film.subtitle.contains("音乐")) return false
        val clean = cleanTitle(film.name)
        if (clean.length !in 2..60 || clean.any(Char::isISOControl) || clean.contains("://")) return false
        return FilmDiscovery.canSuggest(clean)
    }

    private fun ensureDiskLoaded(store: Vault) {
        if (diskLoaded) return
        synchronized(this) {
            if (diskLoaded) return
            val now = System.currentTimeMillis()
            val obj = runCatching { store.json(CACHE_KEY) }.getOrNull()
            if (obj != null) {
                for (k in obj.keys()) {
                    val entry = obj.optJSONObject(k) ?: continue
                    val exp = entry.optLong("e", 0L)
                    if (exp > now) memory[k] = CacheEntry(entry.optString("u", ""), exp)
                }
            }
            diskLoaded = true
        }
    }

    private fun saveCache(store: Vault, key: String, url: String, ttlMs: Long) {
        val exp = System.currentTimeMillis() + ttlMs
        memory[key] = CacheEntry(url, exp)
        if (memory.size > MAX_CACHE_ENTRIES) {
            val now = System.currentTimeMillis()
            memory.entries.removeIf { it.value.expiresAt <= now }
            while (memory.size > MAX_CACHE_ENTRIES) {
                val oldest = memory.entries.minByOrNull { it.value.expiresAt }?.key ?: break
                memory.remove(oldest)
            }
        }
        runCatching {
            val out = JSONObject()
            memory.entries.sortedByDescending { it.value.expiresAt }.take(MAX_CACHE_ENTRIES).forEach { (k, v) ->
                out.put(k, JSONObject().put("u", v.url).put("e", v.expiresAt))
            }
            store.put(CACHE_KEY, out)
        }
    }

    fun clearCache(store: Vault? = null) {
        memory.clear()
        failedUrls.clear()
        diskLoaded = false
        if (store != null) runCatching { store.put(CACHE_KEY, null) }
    }

    /**
     * Automatically looks up a matching Douban poster URL for films missing or failing covers.
     * Respects private mode and `douban.enabled`; uses 2-level cache, in-flight dedup, and light pacing.
     */
    suspend fun doubanCover(film: Film, store: Vault): String {
        if (store.flag("private") || !RecommendationSettings.doubanEnabled(store) || !eligible(film)) return ""
        val clean = cleanTitle(film.name)
        if (clean.length < 2) return ""
        val year = film.year.trim().take(4)
        val key = "${clean.lowercase()}|$year"

        ensureDiskLoaded(store)
        val now = System.currentTimeMillis()
        memory[key]?.let { if (it.expiresAt > now) return it.url }

        val fresh = CompletableDeferred<String>()
        val existing = pending.putIfAbsent(key, fresh)
        if (existing != null) return existing.await()

        return try {
            val resolved = withContext(Dispatchers.IO) {
                doubanGate.withPermit {
                    val wait = nextDoubanAt.get() - System.currentTimeMillis()
                    if (wait in 1..600) delay(wait)
                    nextDoubanAt.set(System.currentTimeMillis() + 180L)
                    fetchDoubanCoverUrl(clean, year)
                }
            }
            saveCache(store, key, resolved, if (resolved.isNotEmpty()) POSITIVE_TTL_MS else NEGATIVE_TTL_MS)
            fresh.complete(resolved)
            resolved
        } catch (ex: CancellationException) {
            fresh.complete("")
            throw ex
        } catch (_: Exception) {
            memory[key] = CacheEntry("", System.currentTimeMillis() + 60_000L)
            fresh.complete("")
            ""
        } finally {
            pending.remove(key, fresh)
        }
    }

    private suspend fun fetchDoubanCoverUrl(cleanTitle: String, year: String): String {
        suspend fun query(term: String): String {
            val encoded = URLEncoder.encode(term.take(60), "UTF-8")
            val json = withTimeoutOrNull(4500L) {
                Net.read(
                    "https://movie.douban.com/j/subject_suggest?q=$encoded",
                    mapOf("Referer" to "https://movie.douban.com/", "User-Agent" to BROWSER_UA),
                    limit = 128 * 1024,
                    publicOnly = true,
                    timeoutSeconds = 5,
                    follow = false,
                    singleAttempt = true
                ).text()
            } ?: return ""
            val hit = DoubanMetadata.parseSuggestHit(json, term, year) ?: return ""
            val upgraded = upgradeDoubanUrl(hit.picture)
            return if (upgraded.web() && Net.isPublicWeb(upgraded)) upgraded else ""
        }

        val direct = query(cleanTitle)
        if (direct.isNotEmpty()) return direct
        val firstToken = cleanTitle.substringBefore(' ').substringBefore('：').substringBefore(':').trim()
        return if (firstToken.length >= 2 && firstToken != cleanTitle) query(firstToken) else ""
    }
}
