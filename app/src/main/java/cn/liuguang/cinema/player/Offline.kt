@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import cn.liuguang.cinema.BuildConfig
import android.app.Notification
import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.*
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.exoplayer.scheduler.Scheduler
import androidx.media3.exoplayer.offline.Download
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Media requests can cross CDNs. Account credentials must never cross origins. */
object MediaNetwork {
    private val base = OkHttpClient.Builder().dns(Net.fastDns)
        .followRedirects(true).followSslRedirects(true).retryOnConnectionFailure(true)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val publicHeaders = setOf("origin","referer","user-agent","accept-language","accept","cache-control")
    private val cloudFamilies = listOf(
        setOf("quark.cn"),
        setOf("uc.cn"),
        setOf("baidu.com", "baidupcs.com"),
        setOf("alipan.com", "aliyundrive.com", "aliyundrive.net"),
        setOf("bilibili.com", "bilivideo.com", "bilivideo.cn")
    )

    internal fun isSameCloudOrOrigin(origin: okhttp3.HttpUrl, target: okhttp3.HttpUrl): Boolean {
        if (target.host == origin.host && target.port == origin.port && target.scheme == origin.scheme) return true
        // Same-provider credentials only cross hosts over standard HTTPS. A
        // signed object-store URL uses its own signature, never the account cookie.
        if (!origin.isHttps || !target.isHttps || origin.port != 443 || target.port != 443) return false
        val o = origin.host.lowercase()
        val t = target.host.lowercase()
        return cloudFamilies.any { domains ->
            domains.any { o == it || o.endsWith(".$it") } && domains.any { t == it || t.endsWith(".$it") }
        }
    }

    internal fun headerAllowed(name: String, sameOrigin: Boolean): Boolean =
        sameOrigin || name.lowercase() in publicHeaders

    internal fun scopedHeaders(origin: okhttp3.HttpUrl?, target: okhttp3.HttpUrl,
                               headers: Map<String, String>): Map<String, String> {
        val same = origin != null && isSameCloudOrOrigin(origin, target)
        return headers.filterKeys { headerAllowed(it, same) }
    }

    internal fun effectiveUserAgent(headers: Map<String, String>, agent: String): String =
        headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.trim()?.takeIf { it.isNotEmpty() }
            ?: agent.trim().takeIf { it.isNotEmpty() }
            ?: "LiuguangCinema/${BuildConfig.VERSION_NAME} (Android)"

    // Subscription fetches do not follow protocol changes. Public media often
    // upgrades from a plain manifest to a secure CDN segment. Validate every hop
    // before OkHttp can follow it, and never downgrade a secure response.
    private inline fun checkedResponse(response: okhttp3.Response, allowed: (okhttp3.HttpUrl) -> Boolean): okhttp3.Response {
        if (response.isRedirect) {
            val origin = response.request.url
            val target = response.header("Location")?.let(origin::resolve)
            if (target == null || (origin.isHttps && !target.isHttps) || !allowed(target)) {
                response.close()
                throw IOException("媒体重定向目标无效")
            }
        }
        return response
    }
    internal val publicTransport by lazy {
        Net.publicEndpointClient.newBuilder()
            .addNetworkInterceptor { chain ->
                if (!Net.publicEndpoint(chain.request().url)) throw IOException("禁止访问本地媒体")
                checkedResponse(chain.proceed(chain.request()),Net::publicEndpoint)
            }.followRedirects(true).followSslRedirects(true).callTimeout(0, TimeUnit.MILLISECONDS).build()
    }
    private val proxyDns = object : okhttp3.Dns {
        // OkHttp may resolve an IP literal through Dns or skip it. The
        // interceptors below verify the site, path and port in both cases.
        override fun lookup(hostname: String): List<java.net.InetAddress> =
            if (hostname == "127.0.0.1") listOf(java.net.InetAddress.getByName(hostname))
            else Net.lookup.lookup(hostname)
    }
    private fun proxyPublicTransport(owner: Catalog, siteHash: String): OkHttpClient {
        fun isAllowedPublicMedia(url: okhttp3.HttpUrl) = owner.ownsPlaybackProxy(url,siteHash) || Net.publicEndpoint(url)
        return base.newBuilder().proxy(java.net.Proxy.NO_PROXY)
            .dns(proxyDns)
            .addInterceptor { chain ->
                if (!isAllowedPublicMedia(chain.request().url)) throw IOException("禁止访问本地媒体")
                chain.proceed(chain.request())
            }
            .addNetworkInterceptor { chain ->
                if (!isAllowedPublicMedia(chain.request().url)) throw IOException("禁止访问本地媒体")
                checkedResponse(chain.proceed(chain.request()),::isAllowedPublicMedia)
            }.followRedirects(true).callTimeout(0, TimeUnit.MILLISECONDS).build()
    }
    fun source(item: Playback? = null,agent: String = "",ranges: okhttp3.Interceptor? = null,
               probe: okhttp3.Interceptor? = null): DataSource.Factory =
        sourceForCatalog(item,runCatching { CinemaData.catalog }.getOrNull(),agent,ranges,probe)

    internal fun sourceForCatalog(item: Playback?,owner: Catalog?,agent: String = "",
                                  ranges: okhttp3.Interceptor? = null,probe: okhttp3.Interceptor? = null): DataSource.Factory {
        val origin = item?.episode?.url?.toHttpUrlOrNull()
        if (item?.cast != null) {
            val root = requireNotNull(origin)
            require(CastStart.allows(root,root))
            val scoped = base.newBuilder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false)
                .addInterceptor { chain ->
                    if (!CastStart.allows(root,chain.request().url)) throw IOException("投屏地址超出当前媒体范围")
                    chain.proceed(chain.request())
                }.build()
            return OkHttpDataSource.Factory(scoped).setUserAgent("LiuguangCinema/${BuildConfig.VERSION_NAME} (Android)")
        }
        val headers = item?.headers.orEmpty().filter { (key, value) ->
            key.lowercase() in setOf("origin","authorization","cookie","referer","user-agent","x-emby-token","accept-language") &&
                value.all { it.code in 32..126 }
        }
        val transport = when {
            item?.publicOnly == true && origin != null && owner != null && owner.ownsPlaybackProxy(origin,item.film.site) -> proxyPublicTransport(owner,item.film.site)
            item?.publicOnly == true -> publicTransport
            else -> base
        }
        val client = if (headers.isEmpty()) transport else transport.newBuilder().addNetworkInterceptor { chain ->
            val req = chain.request()
            val same = origin != null && isSameCloudOrOrigin(origin, req.url)
            val out = req.newBuilder()
            for ((key,value) in headers) {
                if (headerAllowed(key, same)) out.header(key, value) else out.removeHeader(key)
            }
            chain.proceed(out.build())
        }.build()
        val checked = if (ranges == null && probe == null) client else client.newBuilder().apply {
            if (ranges != null) addNetworkInterceptor(ranges)
            // Observe the final response after the transport's redirect and DNS policy.
            if (probe != null) addInterceptor(probe)
        }.build()
        val source = OkHttpDataSource.Factory(checked).setUserAgent(effectiveUserAgent(headers,agent))
        return item?.manifest?.takeIf { own -> origin != null && own.matches(item.episode.url) &&
            (own.responseAddress != null || owner?.ownsPlaybackProxy(origin,item.film.site) == true) }?.wrap(source) ?: source
    }
}

object Offline {
    private lateinit var cache: SimpleCache
    private lateinit var manager: DownloadManager
    private fun requirements(unmetered: Boolean) = Requirements(Requirements.DEVICE_STORAGE_NOT_LOW or
        if (unmetered) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)
    fun onlyUnmetered(context: Context, value: Boolean) {
        CinemaData.vault.put("download.unmetered", value)
        get(context).setRequirements(requirements(value))
    }
    private fun cacheSource(id: String) = CacheDataSource.Factory().setCache(cache)
        .setCacheKeyFactory { spec -> id + ":" + (spec.key ?: spec.uri.toString()).sha256() }
    private fun headers(id: String): Map<String,String> {
        val raw = CinemaData.vault.json("downloads").optJSONObject(id)?.optJSONObject("headers") ?: return emptyMap()
        return raw.keys().asSequence().filter { it.lowercase() in setOf("user-agent","accept-language") }
            .associateWith { raw.text(it) }
    }
    @Synchronized fun get(context: Context): DownloadManager {
        if (!::manager.isInitialized) {
            val app = context.applicationContext
            val provider = StandaloneDatabaseProvider(app)
            cache = SimpleCache(File(app.noBackupFilesDir, "media"), NoOpCacheEvictor(), provider)
            val executor = Executors.newFixedThreadPool(3)
            val downloads = DownloaderFactory { req ->
                val play = Playback(singleFilm("",req.uri.toString(),"download",id = req.id),headers = headers(req.id),
                    publicOnly = CinemaData.vault.json("downloads").optJSONObject(req.id)?.optBoolean("publicOnly") == true)
                val data = cacheSource(req.id).setUpstreamDataSourceFactory(MediaNetwork.source(play, PlaybackOptions.read(CinemaData.vault).agent))
                DefaultDownloaderFactory(data,executor).createDownloader(req)
            }
            manager = DownloadManager(app, DefaultDownloadIndex(provider), downloads).apply {
                maxParallelDownloads = 2
                setRequirements(Offline.requirements(CinemaData.vault.flag("download.unmetered")))
                resumeDownloads()
            }
        }
        return manager
    }
    fun source(context: Context, id: String): DataSource.Factory {
        get(context)
        return cacheSource(id).setUpstreamDataSourceFactory(null).setCacheWriteDataSinkFactory(null)
    }
    fun downloadId(play: Playback) = (play.film.identity + play.episode.name + play.currentLine.name + play.index).sha256()
    suspend fun existing(context: Context) = list(context).map { it.request.id }.toSet()
    /** Select a single supported video rendition and compatible audio, then persist
     * the stream keys with the request. Offline replay must apply the very same keys. */
    private suspend fun prepare(context: Context, play: Playback, id: String, height: Int): Pair<DownloadRequest,Int> {
        val uri = play.episode.url.toUri()
        val manifest = uri.lastPathSegment.orEmpty().substringAfterLast('.').lowercase() in setOf("m3u8","mpd","ism")
        if (!manifest) return DownloadRequest.Builder(id,uri).build() to 0
        return withContext(Dispatchers.Main.immediate) {
            val app = context.applicationContext
            if (CinemaData.vault.flag("download.unmetered") && !requirements(true).checkRequirements(app))
                throw UserProblem("请连接非计费网络并确保空间充足，再选择离线画质")
            val params = androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters.Builder()
                .setMaxVideoSize(Int.MAX_VALUE, if (height > 0) height else Int.MAX_VALUE)
                .setExceedVideoConstraintsIfNecessary(true).setForceHighestSupportedBitrate(true).build()
            val helper = DownloadHelper.Factory().setRenderersFactory(DefaultRenderersFactory(app))
                .setDataSourceFactory(MediaNetwork.source(play,PlaybackOptions.read(CinemaData.vault).agent)).setTrackSelectionParameters(params).create(MediaItem.fromUri(uri))
            try {
                withTimeoutOrNull(25_000) {
                    suspendCancellableCoroutine<Pair<DownloadRequest,Int>> { continuation ->
                        helper.prepare(object : DownloadHelper.Callback {
                            override fun onPrepared(helper: DownloadHelper, wasInitialTimeline: Boolean) {
                                if (!continuation.isActive) return
                                try {
                                    val request = helper.getDownloadRequest(id,null)
                                    val tracks = if (helper.periodCount > 0) helper.getTracks(0).groups.filter { it.type == C.TRACK_TYPE_VIDEO } else emptyList()
                                    val selected = tracks.flatMap { group ->
                                        (0 until group.length).filter(group::isTrackSelected).map { group.getTrackFormat(it).height }
                                    }
                                    if (tracks.isNotEmpty() && selected.isEmpty()) throw UserProblem("没有可下载的视频轨道")
                                    continuation.resume(request to (selected.firstOrNull() ?: 0))
                                } catch (ex: Exception) { continuation.resumeWithException(ex) }
                            }
                            override fun onPrepareError(helper: DownloadHelper, error: IOException) {
                                if (continuation.isActive) continuation.resumeWithException(error)
                            }
                        })
                    }
                } ?: throw UserProblem("读取清晰度超时，请稍后重试")
            } finally { helper.release() }
        }
    }
    suspend fun add(context: Context, play: Playback, height: Int = 0) {
        if (!play.episode.url.web() || play.live || play.cacheId.isNotBlank()) throw UserProblem("请选择可下载的点播分集")
        if (play.headers.keys.any { it.lowercase() !in listOf("user-agent", "accept-language") } ||
            play.film.site.startsWith("ephemeral:")) throw UserProblem("该媒体依赖临时授权，暂不支持离线下载")
        val id = downloadId(play)
        val (request,chosen) = prepare(context,play,id,height)
        currentCoroutineContext().ensureActive()
        val info = JSONObject().put("title",play.title).put("audio",play.audio)
            .put("publicOnly",play.publicOnly).put("height",chosen).put("album",play.film.name).put("episode",play.episode.name).put("added",System.currentTimeMillis())
            .put("headers", JSONObject(play.headers)).put("art",play.film.picture.takeIf { it.web() && '?' !in it && '#' !in it }.orEmpty())
        get(context)
        val old = CinemaData.vault.json("downloads").optJSONObject(id)
        CinemaData.vault.update("downloads") { it.put(id, info) }
        try {
            DownloadService.sendAddDownload(context, TransferService::class.java, request, true)
        } catch (ex: Exception) {
            CinemaData.vault.update("downloads") { if (old != null) it.put(id,old) else it.remove(id) }
            throw ex
        }
    }
    suspend fun list(context: Context): List<Download> {
        val index = withContext(Dispatchers.Main.immediate) { get(context).downloadIndex }
        val stored = withContext(Dispatchers.IO) {
            index.getDownloads().use { rows -> buildList { while(rows.moveToNext()) add(rows.download) } }
        }
        val current = withContext(Dispatchers.Main.immediate) { manager.currentDownloads.associateBy { it.request.id } }
        return stored.map { current[it.request.id] ?: it }
    }

    /** The segment downloader's progress is advisory. Concurrent segment callbacks may
     * report one another out of order. For storage and completed rows use resident spans. */
    internal suspend fun cachedParts(ids: Set<String>): Map<String, Map<String,Long>> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyMap()
        val result = mutableMapOf<String,MutableMap<String,Long>>()
        for (key in cache.keys) {
            ensureActive()
            val id = key.substringBefore(':')
            if (id !in ids) continue
            val count = cache.getCachedSpans(key).sumOf { it.length }
            if (count > 0) result.getOrPut(id) { mutableMapOf() }[key.substringAfter(':')] = count
        }
        result
    }
    internal suspend fun storageRows(context: Context): List<Download> {
        val tasks = list(context)
        val parts = cachedParts(tasks.filter { it.state == Download.STATE_COMPLETED }.mapTo(mutableSetOf()) { it.request.id })
        return tasks.map { t ->
            if (t.state != Download.STATE_COMPLETED) t else {
                val size = parts[t.request.id]?.values?.sum() ?: 0L
                if (size == t.bytesDownloaded) t else Download(t.request,t.state,t.startTimeMs,t.updateTimeMs,
                    t.contentLength,t.stopReason,t.failureReason,DownloadProgress().apply {
                        bytesDownloaded = size
                        percentDownloaded = t.percentDownloaded
                    })
            }
        }
    }
    fun pauseAll(context: Context, pause: Boolean) {
        DownloadService.sendSetStopReason(context, TransferService::class.java, null, if (pause) 1 else Download.STOP_REASON_NONE, true)
    }
    fun label(id: String) = CinemaData.vault.json("downloads").optJSONObject(id)?.text("title") ?: "离线媒体"
    fun play(row: Download): Playback {
        if (row.state != Download.STATE_COMPLETED) throw UserProblem("这一集尚未下载完成")
        val id = row.request.id
        val film = singleFilm(label(id), row.request.uri.toString(), "download", id = id)
        val resume = CinemaData.vault.resume(film)
        return Playback(film, cacheId = id, audio = CinemaData.vault.json("downloads").optJSONObject(id)?.optBoolean("audio") == true,
            cachedTracks = row.request.streamKeys.map { Triple(it.periodIndex,it.groupIndex,it.streamIndex) },
            start = if (resume.finished || !CinemaData.vault.flag("resume",true)) 0 else resume.position)
    }
    fun pause(context: Context, row: Download, pause: Boolean) = DownloadService.sendSetStopReason(context,
        TransferService::class.java, row.request.id, if (pause) 1 else Download.STOP_REASON_NONE, true)
    fun retry(context: Context, row: Download) = DownloadService.sendAddDownload(context, TransferService::class.java, row.request, true)
    fun delete(context: Context, row: Download) {
        if (PlaybackService.instance.value?.current?.cacheId == row.request.id) PlaybackService.instance.value?.end()
        DownloadService.sendRemoveDownload(context, TransferService::class.java, row.request.id, true)
        CinemaData.vault.update("downloads") { it.remove(row.request.id) }
    }
}

class TransferService : DownloadService(306, DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
    "downloads", R.string.downloads, 0) {
    private val notices by lazy { DownloadNotificationHelper(this, "downloads") }
    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensure(this)
    }
    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "island_pause" -> {
                Offline.pauseAll(this, true)
                return START_NOT_STICKY
            }
            "island_resume" -> {
                Offline.pauseAll(this, false)
                return START_NOT_STICKY
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }
    override fun getDownloadManager(): DownloadManager {
        CinemaData.initialize(this)
        return Offline.get(this)
    }
    override fun getScheduler(): Scheduler? = null
    override fun getForegroundNotification(downloads: List<Download>, notMetRequirements: Int): Notification {
        val base = notices.buildProgressNotification(this, R.drawable.notification, null,
            "流光影院 · 离线下载", downloads, notMetRequirements)
        val active = downloads.firstOrNull { it.state == Download.STATE_DOWNLOADING } ?: downloads.firstOrNull()
        val title = active?.let { Offline.label(it.request.id) } ?: "离线下载"
        val percent = active?.percentDownloaded?.takeIf { it.isFinite() && it >= 0f }?.toLong()?.coerceIn(0L,100L)
        val total = active?.contentLength?.takeIf { it > 0L } ?: if (percent != null) 100L else 0L
        val done = if (active != null && active.contentLength > 0L) active.bytesDownloaded else percent ?: -1L
        val paused = active?.state != Download.STATE_DOWNLOADING &&
            downloads.any { it.state == Download.STATE_STOPPED }
        val hasActive = downloads.any { it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED || it.state == Download.STATE_STOPPED }
        FocusIslandNotifier.updateDownloadIsland(this, runCatching { CinemaData.vault }.getOrNull(), title, done, total, hasActive, paused)
        return FocusIslandNotifier.augment(this, base,
            FocusIslandNotifier.downloadPayload(title, done, total, paused))
    }
    override fun onDestroy() {
        FocusIslandNotifier.cancelDownloadIsland(this)
        super.onDestroy()
    }
}
