@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import cn.liuguang.cinema.BuildConfig
import android.app.Notification
import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.offline.*
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.exoplayer.scheduler.Scheduler
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.ParsingLoadable
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.LegalAccess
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
        val forwardedHeaders = object : LinkedHashMap<String, Map<String, String>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > 32
        }
        val safeNames = setOf("referer", "origin", "user-agent", "accept")
        return base.newBuilder().proxy(java.net.Proxy.NO_PROXY)
            .dns(proxyDns)
            .addInterceptor { chain ->
                if (!isAllowedPublicMedia(chain.request().url)) throw IOException("禁止访问本地媒体")
                chain.proceed(chain.request())
            }
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                if (!isAllowedPublicMedia(req.url)) throw IOException("禁止访问本地媒体")
                val pending = if (Net.publicEndpoint(req.url)) synchronized(forwardedHeaders) {
                    forwardedHeaders.remove(req.url.toString())
                } else null
                val outgoing = if (pending.isNullOrEmpty()) req else req.newBuilder().apply {
                    for ((k, v) in pending) if (req.header(k) == null) header(k, v)
                }.build()
                val response = checkedResponse(chain.proceed(outgoing), ::isAllowedPublicMedia)
                if (response.isRedirect && owner.ownsPlaybackProxy(outgoing.url, siteHash)) {
                    val target = response.header("Location")?.let(outgoing.url::resolve)
                    if (target != null && Net.publicEndpoint(target)) {
                        val carried = LinkedHashMap<String, String>()
                        for (name in response.headers.names()) {
                            if (name.lowercase() in safeNames) {
                                val value = response.header(name)?.trim()
                                if (!value.isNullOrEmpty() && value.length <= 2048 && value.none(Char::isISOControl)) {
                                    carried[name] = value
                                }
                            }
                        }
                        if (carried.isNotEmpty()) synchronized(forwardedHeaders) {
                            forwardedHeaders[target.toString()] = carried
                        }
                    }
                }
                response
            }.followRedirects(true).callTimeout(0, TimeUnit.MILLISECONDS).build()
    }
    fun source(item: Playback? = null,agent: String = "",ranges: okhttp3.Interceptor? = null,
               probe: okhttp3.Interceptor? = null): DataSource.Factory =
        sourceForCatalog(item,runCatching { CinemaData.catalog }.getOrNull(),agent,ranges,probe)

    /** Identical upstream policy for the player, per-file proxy and selected subtitles.
     * Instrumentation surrounds the grant so it only observes sanitized requests. */
    internal fun driveClient(item: Playback, ranges: okhttp3.Interceptor? = null,
                             probe: okhttp3.Interceptor? = null): OkHttpClient {
        val access = requireNotNull(item.driveMedia)
        if (!access.usable(item)) throw UserProblem("网盘账号已变化，请重新选择文件")
        return publicTransport.newBuilder().apply {
            if (ranges != null) addNetworkInterceptor(ranges)
            if (probe != null) addInterceptor(probe)
            addInterceptor(access.startCall())
            addNetworkInterceptor(access.authorize(item))
        }.build()
    }

    internal fun sourceForCatalog(item: Playback?,owner: Catalog?,agent: String = "",
                                  ranges: okhttp3.Interceptor? = null,probe: okhttp3.Interceptor? = null): DataSource.Factory {
        val origin = item?.episode?.url?.toHttpUrlOrNull()
        if (item?.driveMedia != null) {
            val source = OkHttpDataSource.Factory(driveClient(item,ranges,probe))
                .setUserAgent(effectiveUserAgent(item.headers,agent))
            return item.manifest?.takeIf { it.matches(item.episode.url) && it.responseAddress != null }
                ?.wrap(source) ?: source
        }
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
        val client = catalogHttp(item,owner,ranges,probe)
        val source = OkHttpDataSource.Factory(client).setUserAgent(effectiveUserAgent(streamHeaders(item),agent))
        return item?.manifest?.takeIf { own -> origin != null && own.matches(item.episode.url) &&
            (own.responseAddress != null || owner?.ownsPlaybackProxy(origin,item.film.site) == true) }?.wrap(source) ?: source
    }

    private fun streamHeaders(item: Playback?) = item?.headers.orEmpty().filter { (key, value) ->
            key.lowercase() in setOf("origin","authorization","cookie","referer","user-agent","x-emby-token","accept-language") &&
                !value.hasSiteMarker() && value.all { it.code in 32..126 }
        }

    /** Player and authenticated phone-to-desktop reads share the same DNS,
     * redirect, header and scoped-account policy. An address alone cannot
     * request arbitrary LAN, personal server or cast traffic. */
    internal fun catalogHttp(item: Playback?, owner: Catalog?, ranges: okhttp3.Interceptor? = null,
                             probe: okhttp3.Interceptor? = null): OkHttpClient {
        require(item?.cast == null && item?.driveMedia == null)
        val origin = item?.episode?.url?.toHttpUrlOrNull()
        val headers = streamHeaders(item)
        val transport = when {
            item?.publicOnly == true && origin != null && owner != null && owner.ownsPlaybackProxy(origin,item.film.site) -> proxyPublicTransport(owner,item.film.site)
            item?.publicOnly == true -> publicTransport
            else -> base
        }
        val client = if (item != null && item.davRoot.isNotEmpty()) {
            require(!item.publicOnly && item.siteMedia == null && Servers.allowedDav(item.davRoot,item.episode.url))
            DavTransport.client(transport,item.davRoot,headers)
        } else if (headers.isEmpty()) transport else transport.newBuilder().addNetworkInterceptor { chain ->
            val req = chain.request()
            val same = origin != null && isSameCloudOrOrigin(origin, req.url)
            val out = req.newBuilder()
            for ((key,value) in headers) {
                if (headerAllowed(key, same)) out.header(key, value) else out.removeHeader(key)
            }
            chain.proceed(out.build())
        }.build()
        val media = item?.siteMedia
        return if (ranges == null && probe == null && media == null) client else client.newBuilder().apply {
            if (ranges != null) addNetworkInterceptor(ranges)
            // Observe the final response after the transport's redirect and DNS policy.
            if (probe != null) addInterceptor(probe)
            if (media != null) {
                if (owner == null || item?.publicOnly != true) throw UserProblem("站点账号授权已变化")
                addInterceptor(media.startCall())
                addNetworkInterceptor(media.authorize(item,owner))
            }
        }.build()
    }
}

object Offline {
    private lateinit var cache: SimpleCache
    private lateinit var manager: DownloadManager
    private lateinit var database: StandaloneDatabaseProvider

    // Reading completed items must never construct a DownloadManager. It would
    // automatically resume unrelated queued transfers while opening the index.
    @Synchronized private fun storage(context: Context): StandaloneDatabaseProvider {
        if (!::cache.isInitialized) {
            val app = context.applicationContext
            val db = StandaloneDatabaseProvider(app)
            cache = SimpleCache(File(app.noBackupFilesDir,"media"),NoOpCacheEvictor(),db)
            database = db
        }
        return database
    }

    internal data class LocalDownload(val id: String, val title: String, val item: MediaItem)

    internal suspend fun completed(context: Context): List<LocalDownload> = withContext(Dispatchers.IO) {
        val names = CinemaData.localVault(context).json("downloads")
        if (names.length() == 0) return@withContext emptyList()
        DefaultDownloadIndex(storage(context)).getDownloads(Download.STATE_COMPLETED).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val req = rows.download.request
                    if (req.uri.scheme !in listOf("https","http") || req.keySetId != null) continue
                    val name = names.optJSONObject(req.id)?.text("title").orEmpty()
                    add(LocalDownload(req.id,name.ifBlank { "已下载媒体" },req.toMediaItem()))
                }
            }
        }
    }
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
            val provider = storage(app)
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
        storage(context)
        return cacheSource(id).setUpstreamDataSourceFactory(null).setCacheWriteDataSinkFactory(null)
    }

    internal class DynamicManifest : ParserException("离线模式无法播放动态 DASH 清单。",null,false,C.DATA_TYPE_MANIFEST)

    // A dynamic MPD can start Media3's own SNTP clock lookup outside the cache
    // data source. Refuse it before DashMediaSource sees the parsed manifest.
    internal object StaticDashParser : ParsingLoadable.Parser<DashManifest> {
        override fun parse(uri: android.net.Uri, inputStream: java.io.InputStream): DashManifest {
            val manifest = DashManifestParser().parse(uri,inputStream)
            if (manifest.dynamic) throw DynamicManifest()
            return manifest
        }
    }

    internal fun localMedia(context: Context, row: LocalDownload): MediaSource {
        val config = checkNotNull(row.item.localConfiguration)
        check(config.uri.scheme in listOf("http","https") && config.drmConfiguration == null)
        val cached = source(context,row.id)
        return when (Util.inferContentTypeForUriAndMimeType(config.uri,config.mimeType)) {
            // Keep the original MediaItem so Media3 applies the downloaded stream keys.
            C.CONTENT_TYPE_DASH -> DashMediaSource.Factory(cached)
                .setManifestParser(StaticDashParser).createMediaSource(row.item)
            C.CONTENT_TYPE_RTSP -> error("实时流无法离线播放。")
            else -> DefaultMediaSourceFactory(cached).createMediaSource(row.item)
        }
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
        if (play.siteMedia != null || play.driveMedia != null || play.headers.keys.any { it.lowercase() !in listOf("user-agent", "accept-language") } ||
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
    NotificationChannels.DOWNLOADS, R.string.downloads, 0) {
    private val notices by lazy { DownloadNotificationHelper(this, NotificationChannels.DOWNLOADS) }
    private var started = false
    override fun onCreate() {
        // DownloadService.onCreate attaches and resumes the download manager.
        // Reject stale notification intents before that lifecycle is started.
        if (!LegalAccess.allowed(this)) { stopSelf(); return }
        super.onCreate()
        started = true
        NotificationChannels.ensure(this)
        FocusIslandNotifier.cancelDownloadIsland(this)
    }
    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        if (!started) {
            if (android.os.Build.VERSION.SDK_INT >= 26 && intent != null) {
                runCatching {
                    NotificationChannels.ensure(this)
                    val notice = Notification.Builder(this, NotificationChannels.DOWNLOADS)
                        .setSmallIcon(R.drawable.notify_download)
                        .setContentTitle(getString(R.string.app_name))
                        .build()
                    startForeground(306, notice)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
            stopSelf()
            return START_NOT_STICKY
        }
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
        val base = notices.buildProgressNotification(this, R.drawable.notify_download, null,
            "流光影院 · 离线下载", downloads, notMetRequirements)
        val jobs = downloads.filter {
            it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED || it.state == Download.STATE_STOPPED
        }
        if (jobs.isEmpty()) return base
        val paused = jobs.all { it.state == Download.STATE_STOPPED }
        val waiting = !paused && jobs.none { it.state == Download.STATE_DOWNLOADING }
        val only = jobs.singleOrNull()
        val title = if (only != null) Offline.label(only.request.id) else "${jobs.size} 项离线下载"
        val known = jobs.all { it.contentLength > 0L }
        val percent = only?.percentDownloaded?.takeIf { it.isFinite() && it >= 0f }?.toLong()
        val total = if (known) jobs.sumOf { it.contentLength } else if (percent != null) 100L else 0L
        val done = if (known) jobs.sumOf { it.bytesDownloaded.coerceIn(0L,it.contentLength) } else percent ?: -1L
        // A full byte count can precede finalization. Media3 still owns the
        // transfer until it supplies a terminal state.
        var payload = FocusIslandNotifier.downloadPayload(title,done,total,paused)
        if (!paused && total > 0 && done >= total)
            payload = payload.copy(state="正在完成",content="正在整理离线文件",smallText="正在完成")
        if (waiting) {
            val label = when {
                notMetRequirements and Requirements.NETWORK_UNMETERED != 0 -> "等待非计费网络"
                notMetRequirements and Requirements.NETWORK != 0 -> "等待网络连接"
                notMetRequirements and Requirements.DEVICE_STORAGE_NOT_LOW != 0 -> "等待存储空间"
                else -> "正在排队"
            }
            payload = payload.copy(state=label,content=label,smallText=label,indeterminate=false)
        }
        return FocusIslandNotifier.downloadNotification(this,CinemaData.vault,base,payload,paused)
    }
    override fun onDestroy() {
        if (!started) return
        FocusIslandNotifier.cancelDownloadIsland(this)
        super.onDestroy()
    }
}
