@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.app.PendingIntent
import android.app.Notification
import android.content.Intent
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.*
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import android.os.SystemClock
import cn.liuguang.cinema.link.LinkService
import cn.liuguang.cinema.link.DeviceSync
import java.net.URI
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import com.google.common.collect.ImmutableList
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.catalog.needsWindow
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.LegalAccess
import cn.liuguang.cinema.widget.CinemaWidgets
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** Applies the local cloud acceleration settings to playback buffering and connections. */
internal object CloudPlayback {
    private val cloudHosts = listOf(
        ".quark.cn", ".uc.cn", ".baidupcs.com", ".aliyundrive.net", ".alipan.com",
        ".115cdn.net", ".123pan.com", ".xunlei.com", ".ctfile.com", ".189.cn", ".139.com"
    )
    fun isCloud(store: Vault, item: Playback): Boolean {
        if (item.driveMedia != null || item.siteMedia != null) return true
        val source = item.cloudSource.ifEmpty { item.film.site }
        if (source.startsWith("server:")) {
            val account = Account.read(store).firstOrNull { it.source == source } ?: return false
            if (account.type !in setOf(Provider.DAV, Provider.JELLY, Provider.EMBY)) return true
        }
        val host = runCatching { URI(item.episode.url).host?.lowercase().orEmpty() }.getOrDefault("")
        return cloudHosts.any { host == it.removePrefix(".") || host.endsWith(it) }
    }
    fun adjustPlan(base: BufferPlan, config: CloudSettings.Accel, cloud: Boolean): BufferPlan {
        if (!cloud || !config.enabled) return base
        val extra = minOf(CloudRangeProxy.MAX_WINDOW.toLong(),
            config.connections.toLong() * config.limitBytes)
        val bytes = (base.bytes.toLong() + extra).coerceAtMost(112L * 1024 * 1024).toInt()
        val ceiling = (base.ceiling.toLong() + extra).coerceAtMost(144L * 1024 * 1024).toInt().coerceAtLeast(bytes)
        // Unlike a progressive socket, a parallel route releases only whole
        // verified slices. Start fast while preserving enough decoded reserve.
        if (base.live || config.threads < 2) return base.copy(bytes=bytes,ceiling=ceiling)
        val startup = maxOf(base.start,if (base.weak) 2600 else 1500).coerceAtMost(base.min)
        val resume = maxOf(base.resume,if (base.weak) 4500 else 3200).coerceAtMost(base.min)
        return base.copy(bytes=bytes,ceiling=ceiling,start=startup,resume=resume)
    }
    /** Bounds simultaneous upstream media connections for cloud links. */
    fun limiter(config: CloudSettings.Accel): okhttp3.Interceptor? {
        if (!config.enabled) return null
        val permits = java.util.concurrent.Semaphore(config.connections, true)
        return okhttp3.Interceptor { chain ->
            if (!permits.tryAcquire(5500, java.util.concurrent.TimeUnit.MILLISECONDS))
                throw java.io.IOException("网盘连接数已满")
            try { chain.proceed(chain.request()) } finally { permits.release() }
        }
    }
}

class PlaybackService : MediaSessionService() {
    companion object {
        val instance = MutableStateFlow<PlaybackService?>(null)
        internal fun liveCaptionsReset(previous: Playback?, next: Playback): Boolean =
            previous == null || previous.historyKey != next.historyKey || previous.audio != next.audio ||
                previous.live != next.live || previous.cacheId != next.cacheId
    }
    private var owned by mutableStateOf<Player?>(null)
    val player: Player get() = checkNotNull(owned)
    val exo get() = owned as? ExoPlayer
    val ijk get() = owned as? IjkEngine
    var options by mutableStateOf(PlaybackOptions())
        private set
    internal var pendingVideo by mutableStateOf<PlaybackOptions?>(null)
        private set
    var plan by mutableStateOf(BufferPlan.plan(2,false,false,false,256))
        private set
    var explanation by mutableStateOf("")
        private set
    var decoderName by mutableStateOf("")
        private set
    var prefetched by mutableStateOf(false)
        private set
    var stalls by mutableIntStateOf(0)
        private set
    var bitrate by mutableIntStateOf(0)
        private set
    private var bandwidth: DefaultBandwidthMeter? = null
    val estimate get() = bandwidth?.bitrateEstimate ?: 0L
    // Scoped to a resolved episode. Reopening one variant keeps hysteresis and a manual lock,
    // but never copies a bandwidth estimate, captions or request headers to a new title.
    private var delivery = DeliveryMeter()
    private var link = LinkGuard(false)
    private var ongoing: StreamingSamples? = null
    internal val protecting get() = link.active
    internal val feedback = QualityFeedback()
    internal val videoSwitch = VideoSwitch()
    private var nativeAnnounced = false
    private var preparingAuto = false
    private var indexed by mutableStateOf<IndexedVideo?>(null)
    private var skipIndex = false
    private var fallbackStream: Playback? = null
    private var restoringStream = false
    private var preparedIndex = false
    internal val nativeVideo get() = indexed != null
    internal val visibleStream get() = feedback.showing?.url ?: current?.stream.orEmpty()
    private var adaptive = AdaptiveQuality()
    private val livePressure = LivePressure()
    private var sampleListener: androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener? = null
    private var variants = emptyList<StreamChoice>()
    private var variant: StreamChoice? = null
    private var audioRate = 0L
    internal var sourceAutomatic by mutableStateOf(false)
        private set
    internal val canAdaptSource get() = exo != null &&
        (nativeVideo || (variants.size > 1 && variant != null) || current?.liveTiers?.isNotEmpty() == true)

    private var streamSwitch: Job? = null
    private val failedBackupUrls = linkedSetOf<String>()
    private var preResolvedNext: Triple<String, Long, Playback>? = null
    private fun nextKey(next: Playback) = "${next.film.identity}|${next.line}|${next.index}"
    private fun cancelStreamSwitch() {
        streamSwitch?.cancel()
        streamSwitch = null
        preparingAuto = false
    }

    private fun resetMeasurements() {
        if (preparingAuto) cancelStreamSwitch()
        ongoing?.reset()
        delivery = DeliveryMeter()
        link.reset()
        adaptive.interrupted()
    }

    private fun stopSampling() {
        cancelStreamSwitch()
        videoSwitch.clear()
        sampleListener?.let { bandwidth?.removeEventListener(it) }
        sampleListener = null
        link.reset()
        ongoing = null
        loadPolicy?.guard = null
        loadPolicy?.samples = null
    }

    private fun startSampling(media: Playback, continuing: Boolean) {
        livePressure.reset()
        val monitor = options.weakNetwork && exo != null && media.episode.url.web() &&
            media.cacheId.isBlank() && media.cast == null && !media.discImage && media.film.site != "ephemeral:magnet"
        link = LinkGuard(monitor,media.live)
        if (monitor) {
            loadPolicy?.guard = link
            ongoing = StreamingSamples()
            loadPolicy?.samples = ongoing
        }
        delivery = DeliveryMeter()
        if (!continuing) {
            adaptive = AdaptiveQuality()
            sourceAutomatic = options.adaptive &&
                (media.biliAccess == null || store.string("bili.quality","auto") == "auto")
        } else adaptive.interrupted()
        variants = if (media.resolvedIndex == media.index && media.streams.size > 1 && !media.live &&
            media.cast == null && media.cacheId.isBlank() && !media.audio && exo != null)
            SourceLadder.steps(media.streams,media.stream) else emptyList()
        variant = variants.firstOrNull { it.url == media.stream }
        audioRate = media.audioStreams.firstOrNull { it.url == media.audioStream }?.bps ?: 0L
        val meter = bandwidth ?: return
        val epoch = selection
        val listener = androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener { ms, count, _ ->
            if (!closing && epoch == selection && bandwidth === meter && count > 0)
                delivery.record(SystemClock.elapsedRealtime(),count,ms,meter.timeToFirstByteEstimateUs)
        }
        sampleListener = listener
        meter.addEventListener(android.os.Handler(mainLooper),listener)
    }

    private fun adapt(now: Long): Boolean {
        val media = current ?: return false
        val active = exo ?: return false
        val sample = delivery.read(now)
        val recent = ongoing?.latest(now) ?: sample
        if (prepared && active.playWhenReady && !seeking && !boosting && !ended &&
            recovery?.isActive != true && failure.isEmpty()) {
            val video = (feedback.showing ?: variant)?.bps?.takeIf { it > 0 } ?: bitrate.coerceAtLeast(0).toLong()
            val audio = audioRate.takeIf { it > 0 } ?: active.audioFormat?.bitrate?.coerceAtLeast(0)?.toLong() ?: 0L
            link.observe(now,recent,active.totalBufferedDuration,active.playbackParameters.speed,
                video + audio,active.isLoading,buffering)
        } else link.reset()
        if (media.live) {
            if (!prepared || !active.playWhenReady || !sourceAutomatic || media.liveTiers.isEmpty() ||
                recovery?.isActive == true || streamSwitch?.isActive == true || failure.isNotEmpty() || ended ||
                !canRecoverSite()) return false
            val tier = livePressure.lower(media,now,buffering,active.totalBufferedDuration) ?: return false
            changeLiveTier(media,tier,automatic=true)
            return true
        }
        if (!prepared || media.audio || !active.playWhenReady || seeking || boosting ||
            recovery?.isActive == true || streamSwitch?.isActive == true || nextLookup?.isActive == true || failure.isNotEmpty() || ended) {
            adaptive.interrupted()
            return false
        }
        val step = adaptive.next(now,if (link.active) recent else sample,
            active.totalBufferedDuration,active.playbackParameters.speed,
            buffering,sourceAutomatic && canAdaptSource && !nativeVideo &&
                quality.groups.none { it.type == C.TRACK_TYPE_VIDEO && it.isAdaptiveSupported && it.isSelected } &&
                active.isCurrentMediaItemSeekable &&
                (active.duration <= 0 || active.duration-active.currentPosition > 8000),
            variant,bitrate,audioRate,variants,link.active) ?: return false
        changeStream(media,step,automatic=true)
        return current !== media || streamSwitch?.isActive == true
    }

    internal fun automaticStream(item: Playback) {
        if (current !== item || closing || exo == null) return
        cancelStreamSwitch()
        videoSwitch.automatic()
        sourceAutomatic = true
        livePressure.reset()
        adaptive = AdaptiveQuality()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setForceHighestSupportedBitrate(false).clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,false).build()
    }

    internal fun lockVideoTrack(item: Playback) {
        if (current !== item) return
        cancelStreamSwitch()
        sourceAutomatic = false
    }

    /** Use a queue boundary for compatible live/DASH/HLS tracks. Once
     * fully buffered, there may never be another chunk selection callback. */
    internal fun selectVideoTrack(item: Playback, group: Tracks.Group, track: Int): Boolean {
        val active = exo ?: return false
        if (closing || current !== item || group.type != C.TRACK_TYPE_VIDEO ||
            group !in active.currentTracks.groups || track !in 0 until group.length || !group.isTrackSupported(track)) return false
        lockVideoTrack(item)
        val atEnd = !active.isCurrentMediaItemLive && active.duration > 0 && active.bufferedPosition >= active.duration-50
        if (!atEnd && videoSwitch.pin(group,track)) return true
        videoSwitch.automatic()
        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
            .setForceHighestSupportedBitrate(false).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup,track)).build()
        return true
    }

    private var waitingSince = 0L
    private var prefetch: Job? = null
    private var lastDisruption = 0L
    private var prefetchFailed = false
    private var loadPolicy: StreamLoadControl? = null
    internal val targetBytes get() = loadPolicy?.target ?: plan.bytes
    private var videoOutput: CompletableDeferred<Unit>? = null
    private var videoHosts = 0
    private var display = DisplayProfile.read(null)
    private var picture: PicturePipeline? = null
    private var omitEffects = false
    private var pictureRetry: Job? = null
    internal var inputFormat by mutableStateOf<Format?>(null)
        private set
    internal var pictureRoute by mutableStateOf(PictureRoute.DIRECT)
        private set
    internal val drewClarity get() = picture?.effect?.drewFrame == true
    internal val conversion get() = picture?.conversion.orEmpty()
    // Keep the native output attached while the same HDR episode is reopened. Dropping
    // back to Texture in the gap before a format event causes a second decoder rebind.
    private var nativeSurface by mutableStateOf(false)
    internal val videoSurface get() = options.surface || nativeSurface
    internal fun attachVideoHost(screen: android.view.Display? = null): () -> Unit {
        display = DisplayProfile.read(screen)
        screenRate = screen?.refreshRate ?: 0f
        nativeHealth.reset()
        videoHosts++
        return {
            videoHosts--
            if (videoHosts == 0) videoOutput?.complete(Unit)
        }
    }
    private var recovery: Job? = null
    private val attempted = mutableSetOf<Int>()
    private var recoverySite: Site? = null
    private var recoveryRevision = -1L
    private var retriedOpen = false
    private var attemptedEngine = false
    private var recoveredDecoder = false
    private val health = DecoderHealth()
    private val nativeHealth = NativeVideoHealth()
    private var screenRate = 0f
    private var softwareAlternative = ""
    private var checkedMime = ""
    private lateinit var session: MediaSession
    private lateinit var transport: SessionTransport
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store get() = CinemaData.vault
    var current by mutableStateOf<Playback?>(null)
        private set
    var failure by mutableStateOf("")
        private set
    internal var rangeRestricted by mutableStateOf(false)
        private set
    internal var biliRefreshing by mutableStateOf(false)
        private set
    private var biliRefreshTried = false
    internal var hlsTimeline by mutableStateOf<HlsTimeline?>(null)
        private set
    internal var hlsEditable by mutableStateOf(false)
        private set
    private var hlsBypass=false
    // A background completion, PiP window or transport button cannot
    // present a site's challenge or grant access to a private share. Keep
    // only this selection's pending response until the full player resumes.
    internal class EpisodePrompt(val owner: Playback, val next: Playback, val site: Site,
        val revision: Long, val issue: SitePlaybackInteractionException?, val share: String?) {
        val token = Any()
    }
    internal var pendingEpisode by mutableStateOf<EpisodePrompt?>(null)
        private set
    private var acceptedEpisode: Any? = null

    private fun clearEpisodePrompt() {
        pendingEpisode = null
        acceptedEpisode = null
    }

    internal fun currentEpisodePrompt(p: EpisodePrompt): Boolean {
        val catalog = CinemaData.catalog
        return !closing && current === p.owner && (pendingEpisode === p || acceptedEpisode === p.token) &&
            p.revision == catalog.playbackRevision && catalog.find(p.site.hash) === p.site && catalog.authorized(p.site)
    }

    internal fun consumeEpisodePrompt(p: EpisodePrompt): Boolean {
        if (p !== pendingEpisode) return false
        val valid = currentEpisodePrompt(p)
        pendingEpisode = null
        if (!valid) {
            if (current === p.owner) explanation = "站点已变化，请重新选择剧集"
            return false
        }
        acceptedEpisode = p.token
        explanation = ""
        return true
    }
    internal var biliBlocked by mutableStateOf<Playback?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var ended by mutableStateOf(false)
        private set
    var quality by mutableStateOf(Tracks.EMPTY)
        private set
    private var lastSaved = -1L
    private var lastSavedAt = 0L
    private val userSeeks = UserSeekProgress()
    private var seekRecord: Job? = null
    private var prepared = false
    private var seeking = false
    private var retried = false
    /** A live stream inside a catalog episode still uses the episode's source
     * and line selectors. Only its timeline is a moving window. */
    internal var rollingWindow by mutableStateOf(false)
        private set
    private var closing = false
    private var selection = 0L
    private var nextLookup: Job? = null
    private var episodeOrder by mutableStateOf<EpisodeOrder?>(null)
    val viewing = ViewingPlan()
    private var preferredSpeed: Float? = null
    var boosting by mutableStateOf(false)
        private set
    fun beginBoost() {
        if (boosting || !playing || rollingWindow || current?.live != false || closing) return
        val saved = player.playbackParameters.speed
        if (saved >= 3f) return
        preferredSpeed = saved
        player.setPlaybackSpeed(maxOf(2f, (saved + .5f).coerceAtMost(3f)))
        boosting = true
    }
    fun endBoost() {
        val rate = preferredSpeed ?: return
        preferredSpeed = null
        boosting = false
        owned?.setPlaybackSpeed(rate)
    }
    val captions = LiveCaptions()
    private var manifestProbe: ManifestProbe? = null
    private var cloudProxy: CloudRangeProxy? = null
    private fun getCloudProxy(): CloudRangeProxy = cloudProxy ?: CloudRangeProxy().also {
        cloudProxy = it
        it.onRangeUnsupported = { url -> cloudRangeUnsupported(url) }
    }
    private fun cloudRangeUnsupported(url: String) {
        scope.launch {
            val item = current ?: return@launch
            if (closing || current !== item || item.episode.url != url) return@launch
            rangeRestricted = true
            explanation = "该来源不支持随机访问，已按顺序播放，无法拖动进度"
        }
    }
    internal val davReadAhead get() = if (current?.davRoot.isNullOrEmpty()) ""
        else cloudProxy?.davReadAhead()?.ifEmpty { null } ?: "直接读取"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::session.isInitialized) { stopSelf(); return START_NOT_STICKY }
        when (intent?.action) {
            "island_toggle" -> if (owned != null && current != null) {
                if (player.isPlaying) player.pause() else player.play()
                return START_NOT_STICKY
            }
            "island_next" -> if (owned != null && canAdvance(1)) {
                advance(1)
                return START_NOT_STICKY
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private val listener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (rollingWindow || closing || reason != Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE || timeline.isEmpty) return
            val active = exo ?: return
            val item = current ?: return
            if (active.currentTimeline != timeline || active.currentMediaItem?.mediaId != item.historyKey ||
                !active.isCurrentMediaItemLive || !active.isCurrentMediaItemDynamic) return
            rollingWindow = true
            stopPrefetch()
            if (!item.live && active.playbackParameters.speed != 1f) active.setPlaybackSpeed(1f)
        }
        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            if (width > 0 && height > 0) videoOutput?.complete(Unit)
        }
        override fun onTracksChanged(tracks: Tracks) {
            quality = tracks
            if (exo != null && tracks.groups.any { group ->
                    group.type == C.TRACK_TYPE_VIDEO && (0 until group.length).any {
                        group.isTrackSelected(it) && PicturePolicy.nativeSignal(group.getTrackFormat(it))
                    }
                }) nativeSurface = true
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            health.reset()
            resetMeasurements()
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                seeking = player.playbackState == Player.STATE_BUFFERING
            }
            stopPrefetch()
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            resetMeasurements()
            stopPrefetch()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            health.reset()
            if (!playWhenReady) {
                resetMeasurements()
                endBoost()
                livePressure.reset()
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playing = isPlaying
            if (!isPlaying) { stopPrefetch(); persist() }
            runCatching { CinemaWidgets.updateAll(this@PlaybackService) }
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            val nextBuffering = playbackState == Player.STATE_BUFFERING
            if (nextBuffering && !buffering) {
                stopPrefetch()
                waitingSince = SystemClock.elapsedRealtime()
                if (prepared && !seeking && player.playWhenReady) {
                    stalls++
                    link.stall(waitingSince)
                    if (current?.liveTiers?.isNotEmpty() == true) livePressure.stall(waitingSince)
                    else adaptive.stall(waitingSince)
                    PlaybackHealth.buffering()
                }
            } else if (!nextBuffering) { waitingSince = 0; seeking = false }
            buffering = nextBuffering
            ended = playbackState == Player.STATE_ENDED
            if (playbackState == Player.STATE_READY) {
                prepared = true
                manifestProbe = null
                PlaybackHealth.ready()
                failure = ""
                recovery?.cancel(); recovery = null
            } else if (ended) {
                captions.stop()
                persist()
                val id = selection
                scope.launch {
                    yield()
                    if (id != selection || !ended) return@launch
                    if (viewing.loopEnd > viewing.loopStart && player.isCurrentMediaItemSeekable) {
                        player.seekTo(viewing.loopStart)
                        player.play()
                    } else finishEpisode()
                }
            }
        }
        override fun onRenderedFirstFrame() {
            announceNative()
        }
        override fun onPlayerError(error: PlaybackException) {
            MediaDocumentFailure.find(error)?.let { document ->
                val item = current ?: return
                val active = exo ?: return
                if (closing || active.playerError !== error) return
                val probe = manifestProbe
                val id = selection
                buffering = false
                captions.stop()
                recovery?.cancel()
                recovery = scope.launch {
                    yield()
                    if (id != selection || current !== item || owned !== active ||
                        active.playerError !== error || closing) return@launch
                    val next = if (!prepared) probe?.takePage(item) else null
                    recovery = null
                    if (next == null) {
                        PlaybackHealth.error(error.errorCode)
                        failure = document.kind.notice
                    } else open(next,force=true,overrideEngine="exo",recovering=true,playNow=active.playWhenReady)
                }
                return
            }
            if (retryManifest(error) || restoreQuality(error)) return
            if (fallbackStream != null || videoSwitch.manual) {
                fallbackStream = null
                feedback.unavailable(SystemClock.elapsedRealtime(),sourceAutomatic)
            }
            PlaybackHealth.error(error.errorCode)
            captions.stop()
            buffering = false
            val item = current ?: return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && !retried) {
                retried = true
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            val problem=generateSequence<Throwable>(error) { it.cause }.take(12).filterIsInstance<DiscProblem>().firstOrNull()
            if (problem!=null) {
                failure=problem.message ?: "镜像读取失败"
                return
            }
            if ((error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
                    error.errorCode / 1000 == 4 || error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) &&
                withoutEffects("画面处理不可用，已恢复原生输出")) return
            if (attemptRecovery(item,error)) return
            val http = generateSequence<Throwable>(error) { it.cause }.take(12)
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()?.responseCode
            if (http == 403 && !biliRefreshTried && BiliClient.refreshable(item) &&
                item.biliAccess?.usable(store) == true && !store.flag("private")) {
                biliRefreshTried = true
                if (refreshBili(item)) return
            }
            failure = when (http) {
                401 -> "来源拒绝访问（HTTP $http），请确认登录或选择其他来源"
                403 -> if (BiliClient.refreshable(item)) "哔哩哔哩播放地址已过期，请刷新 B 站地址"
                    else "来源拒绝访问（HTTP $http），请确认登录或选择其他来源"
                404,410 -> "此播放地址已失效（HTTP $http），请刷新详情或换源"
                else -> when (error.errorCode / 1000) {
                2 -> if (item.cacheId.isNotBlank()) "离线分片不完整，请重新下载" else "未能读取媒体，请检查网络、登录状态或文件权限"
                3 -> "媒体格式不受支持，请尝试其他线路"
                4 -> "当前解码器不支持此格式，请在设置里更换解码方式"
                6 -> "媒体需要有效的版权授权"
                else -> "播放中断，请重试或换源"
                } + " · " + error.errorCode
            }
        }
    }

    /** Metadata callbacks run on the video thread. Only a new output format
     * crosses to the main thread. The scheduled release clock avoids announcing
     * a rendition while the old video queue is still visible. */
    private fun watchFrames(active: ExoPlayer, item: Playback) {
        val epoch = selection
        videoSwitch.open { automatic ->
            if (!closing && active === exo && epoch == selection && active.playerError == null &&
                (!automatic || sourceAutomatic)) {
                if (!automatic) sourceAutomatic = true
                if (feedback.hasPicture) feedback.failed(SystemClock.elapsedRealtime(),automatic,true)
                else if (!automatic) feedback.unavailable(SystemClock.elapsedRealtime(),false)
            }
        }
        var last: Format? = null
        active.setVideoFrameMetadataListener { _, releaseNs, format, _ ->
            if (last !== format) {
                last = format
                val wait = ((releaseNs - System.nanoTime()) / 1_000_000).coerceIn(0,180)
                scope.launch {
                    if (wait > 0) delay(wait)
                    if (closing || selection != epoch || active !== exo || active.playerError != null ||
                        item.historyKey != current?.historyKey || format.width <= 0 || format.height <= 0) return@launch
                    val choice = indexed?.choice(format.id) ?: variant.takeIf { indexed == null }
                    fallbackStream = null
                    preparedIndex = indexed != null
                    val params = active.trackSelectionParameters
                    val automatic = if (canAdaptSource) sourceAutomatic else
                        !videoSwitch.manual && !params.forceHighestSupportedBitrate && params.overrides.keys.none { it.type == C.TRACK_TYPE_VIDEO }
                    feedback.rendered(SystemClock.elapsedRealtime(),format.width,format.height,
                        format.bitrate,format.frameRate,choice,item.streams.indexOf(choice),automatic)
                }
            }
        }
    }

    private fun announceNative() {
        val active = ijk ?: return
        val item = current ?: return
        if (closing || nativeAnnounced || active.renderedEvents() <= 0 || active.playerError != null) return
        val size = active.videoSize
        if (size.width <= 0 || size.height <= 0) return
        nativeAnnounced = true
        fallbackStream = null
        val choice = item.streams.firstOrNull { it.url == item.stream }
        feedback.rendered(SystemClock.elapsedRealtime(),size.width,size.height,
            choice?.bps?.toInt() ?: -1,choice?.fps ?: 0f,choice,item.streams.indexOf(choice),false)
    }

    private fun restoreQuality(error: PlaybackException): Boolean {
        val target = current ?: return false
        val previous = fallbackStream
        val fallbackIndex = indexed != null && !skipIndex && !preparedIndex
        if (closing || recovery?.isActive == true || previous == null && !fallbackIndex ||
            !accessCurrent(target) || previous != null && !accessCurrent(previous) ||
            recoverySite != null && !canRecoverSite()) return false
        val causes = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
        if (causes.any { it is javax.net.ssl.SSLException || it is SecurityException ||
            it is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException && it.responseCode in setOf(401,403,407,451) } ||
            error.errorCode / 1000 == 6 || error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION) return false
        val active = player
        val epoch = selection
        val mark = if (target.live) 0L else handoffPosition()
        val running = active.playWhenReady
        fallbackStream = null
        if (previous != null) feedback.failed(SystemClock.elapsedRealtime(),sourceAutomatic,false)
        recovery = scope.launch {
            yield()
            if (closing || selection != epoch || target !== current || active.playerError !== error ||
                !accessCurrent(target) || recoverySite != null && !canRecoverSite()) return@launch
            recovery = null
            skipIndex = fallbackIndex
            restoringStream = previous != null
            open((previous ?: target).copy(start=mark),force=true,overrideEngine=options.engine,recovering=true,playNow=running)
        }
        return true
    }

    private fun lockIndexed(item: Playback, choice: StreamChoice): Boolean {
        val set = indexed ?: return false
        val active = exo ?: return false
        for (group in active.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                if (set.choice(group.getTrackFormat(i).id) != choice || !group.isTrackSupported(i)) continue
                return selectVideoTrack(item,group,i)
            }
        }
        return false
    }

    private fun retryManifest(error: PlaybackException): Boolean {
        val item = current ?: return false
        val active = exo ?: return false
        if (closing || prepared || active.playerError !== error) return false
        val manifest = manifestProbe?.take(item.episode.url,error.errorCode) ?: return false
        val id = selection
        recovery?.cancel()
        recovery = scope.launch {
            // Media3 finishes dispatching the failed source's callbacks first.
            yield()
            if (id == selection && current === item && owned === active &&
                active.playerError === error && !closing) {
                recovery = null
                open(item.copy(manifest=manifest),force=true,overrideEngine="exo",recovering=true,
                    playNow=active.playWhenReady)
            }
        }
        return true
    }

    /** A graph error cannot be fixed by changing episodes or credentials. Drop the
     * optional processing once and keep the current route, pause and speed. */
    private fun withoutEffects(reason: String): Boolean {
        val item = current ?: return false
        val active = exo ?: return false
        if (closing || picture?.route == null || picture?.route == PictureRoute.DIRECT) return false
        if (pictureRetry?.isActive == true) return true
        if (omitEffects) return false
        val id = selection
        pictureRetry = scope.launch {
            yield()
            if (id == selection && current === item && owned === active && !closing) {
                val mark = if (item.live || rollingWindow) 0L else active.currentPosition.coerceAtLeast(if (prepared) 0L else item.start)
                pictureRetry = null
                omitEffects = true
                explanation = reason
                open(item.copy(start = mark),force = true,overrideEngine = "exo",recovering = true,
                    playNow = active.playWhenReady)
            }
        }
        return true
    }

    private fun buildExo(): ExoPlayer {
        val config = options
        val effects = if (omitEffects || (!config.clarity && !config.restoreColor) || config.tunnel ||
            getSystemService(android.app.ActivityManager::class.java).isLowRamDevice ||
            getSystemService(android.os.PowerManager::class.java).isPowerSaveMode) null
            else PicturePipeline(config,display)
        picture = effects
        // Never seed a slow link with the throughput of a preceding local transfer or a faster network.
        val meter = DefaultBandwidthMeter.Builder(this).apply {
            if (plan.weak) setInitialBitrateEstimate(620_000L).setSlidingWindowMaxWeight(780)
        }.setResetOnNetworkTypeChange(true).build()
        bandwidth = meter
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildVideoRenderers(context: android.content.Context,extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,enableDecoderFallback: Boolean,eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,allowedVideoJoiningTimeMs: Long,
                out: ArrayList<androidx.media3.exoplayer.Renderer>) {
                if (effects != null) {
                    out += effects.renderer(androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder(context)
                        .setCodecAdapterFactory(codecAdapterFactory)
                        .setMediaCodecSelector(mediaCodecSelector)
                        .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                        .setEnableDecoderFallback(enableDecoderFallback)
                        .setEventHandler(eventHandler).setEventListener(eventListener)
                        .setMaxDroppedFramesToNotify(30))
                    return
                }
                val start = out.size
                super.buildVideoRenderers(context,extensionRendererMode,mediaCodecSelector,enableDecoderFallback,
                    eventHandler,eventListener,allowedVideoJoiningTimeMs,out)
                // Oreo's synchronous software video codec can monopolize a whole player
                // iteration at 3x and starve the PCM sink despite a full network buffer.
                // Budget a video pass without delaying audio or growing the PCM queue.
                if (android.os.Build.VERSION.SDK_INT <= 27 && !options.tunnel) {
                    for (i in start until out.size)
                        (out[i] as? androidx.media3.exoplayer.video.MediaCodecVideoRenderer)?.setRenderTimeLimitMs(5)
                }
            }
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean,
                                        enableAudioTrackPlaybackParams: Boolean) =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .apply {
                        // PCM already queued at the old tempo must play out before Sonic can switch.
                        // Keep Media3's platform minimum, 250 ms floor and encoded output buffers.
                        if (android.os.Build.VERSION.SDK_INT>=29 && !config.tunnel && !plan.weak)
                            setAudioOutputProvider(androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context)
                                .setAudioTrackBufferSizeProvider(androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider.Builder()
                                    .setMaxPcmBufferDurationUs(290_000).build()).build())
                    }
                    .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(androidx.media3.exoplayer.audio.TeeAudioProcessor(captions))).build()
        }.setEnableDecoderFallback(true)
        renderers.setMediaCodecSelector { mime, secure, tunnel ->
            val list = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunnel)
            when (config.decoder) {
                "soft" -> list.sortedByDescending { it.softwareOnly }
                "hardware" -> list.sortedByDescending { it.hardwareAccelerated }
                else -> list
            }
        }
        val control = plan.loadControl()
        loadPolicy = control as? StreamLoadControl
        val created = ExoPlayer.Builder(this, renderers)
            .setLoadControl(control).setTrackSelector(plan.selector(this, options,videoSwitch)).setBandwidthMeter(meter)
            .setAudioAttributes(AudioAttributes.DEFAULT, !options.mix)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_LOCAL).build()
        created.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (owned === created && current != null) {
                    PlaybackHealth.dropped(droppedFrames)
                    if (droppedFrames >= 30 && elapsedMs in 1..3500L && created.isPlaying &&
                        created.playbackParameters.speed <= 1.5f && !buffering)
                        withoutEffects("画面负载较高，已优先保证播放流畅")
                }
            }
            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long,
                                         elapsedSinceLastFeedMs: Long) {
                if (owned === created && current != null) PlaybackHealth.underrun()
            }
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (owned === created && current != null) PlaybackHealth.rendered()
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long,
                                                    initializationDurationMs: Long) {
                if (owned === created) decoderName = name
            }
            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
                                                     decoderReuseEvaluation: DecoderReuseEvaluation?) {
                if (owned !== created || current == null) return
                inputFormat = format
                nativeSurface = PicturePolicy.nativeSignal(format)
                pictureRoute = effects?.route ?: PictureRoute.DIRECT
                if (pictureRoute != PictureRoute.DIRECT &&
                    pictureRoute != PicturePolicy.route(format,display,config,android.os.Build.VERSION.SDK_INT)) {
                    withoutEffects("片源画面规格已变化，使用原生输出")
                }
                bitrate = format.bitrate
                val mime = format.sampleMimeType ?: return
                if (checkedMime == mime) return
                checkedMime = mime
                softwareAlternative = ""
                val id = selection
                scope.launch {
                    val name = withContext(Dispatchers.Default) {
                        runCatching { MediaCodecSelector.DEFAULT.getDecoderInfos(mime,false,false)
                            .firstOrNull { it.softwareOnly }?.name }.getOrNull()
                    }
                    if (id == selection && owned === created && checkedMime == mime) softwareAlternative = name.orEmpty()
                }
            }
        })
        return created
    }

    override fun onCreate() {
        super.onCreate()
        if (!LegalAccess.allowed(this)) { stopSelf(); return }
        CinemaData.initialize(this)
        NotificationChannels.ensure(this)
        FocusIslandNotifier.cancelPlaybackIsland(this)
        setMediaNotificationProvider(CinemaNotificationProvider())
        options = PlaybackOptions.read(store)
        plan = BufferPlan.choose(this,options,false)
        owned = if (options.engine == "ijk") IjkEngine(this) else buildExo()
        player.addListener(listener)
        val open = PendingIntent.getActivity(this, 31, Intent(this, MainActivity::class.java)
            .setAction("resume_playback").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        transport = SessionTransport(player,this)
        session = MediaSession.Builder(this, transport).setSessionActivity(open).build()
        instance.value = this
        runCatching { CinemaWidgets.updateAll(this) }
        scope.launch {
            // A foreground player may outlive the activity that initiated it.
            // Stop consuming an already open response as soon as access changes.
            store.siteAccountRevision.collect {
                if (current?.let { !accessCurrent(it) } == true) end()
            }
        }
        scope.launch {
            while (isActive) {
                val waitingIntro = playing && viewing.timing.keepOpening &&
                    player.currentPosition < viewing.timing.opening && player.currentPosition >= viewing.timing.opening-1500
                delay(if (playing && (viewing.loopEnd > 0 || waitingIntro)) 110 else 660)
                val now = SystemClock.elapsedRealtime()
                if (ijk != null && !nativeAnnounced) announceNative()
                if (viewing.due(now)) {
                    player.pause()
                    explanation = "已到定时暂停时间"
                    continue
                }
                if (playing && !rollingWindow && player.isCurrentMediaItemSeekable) {
                    val intro = viewing.introSeek(player.currentPosition,player.duration)
                    if (intro > 0 && player.currentPosition < intro) { player.seekTo(intro); continue }
                    val restart = viewing.repeatAt(player.currentPosition,now)
                    if (restart != null) { player.seekTo(restart); continue }
                }
                if (buffering && player.playWhenReady && waitingSince != 0L && SystemClock.elapsedRealtime() - waitingSince >
                    (if (link.active) 55000L else 36000L) && recovery?.isActive != true) {
                    val media = current
                    if (media != null && media.episode.url.web()) {
                        waitingSince = 0
                        if (!attemptRecovery(media, PlaybackException("buffer timeout",null,PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))) {
                            failure = "连接超时，请重试或更换线路"
                            player.pause()
                        }
                    }
                }
                if (adapt(now) || recoverNativeVideo(now) || recoverSlowVideo() || !playing) continue
                if (rollingWindow) continue
                schedulePrefetch(now)
                val linked = LinkService.sendingProgress && current?.film?.site?.length == 64 && !store.flag("private")
                if (ProgressSchedule.due(linked,player.currentPosition,lastSaved,now-lastSavedAt))
                    persistProgress(periodic = true)
                if (player.isCurrentMediaItemSeekable && !seeking && viewing.reachedCredits(player.currentPosition,player.duration)) {
                    val bonus = viewing.timing.bonusStart(player.duration)
                    if (bonus!=null) {
                        if (player.currentPosition<bonus) {
                            player.seekTo(bonus)
                            explanation="已跳到片尾彩蛋"
                        }
                    } else if (viewing.remaining>0 || (store.flag("next",true) && canAdvance(1))) {
                        persist()
                        finishEpisode()
                    } else {
                        player.seekTo(player.duration)
                        player.pause()
                    }
                }
            }
        }
    }
    private fun stopPrefetch() {
        nativeHealth.reset()
        prefetch?.cancel()
        lastDisruption = SystemClock.elapsedRealtime()
    }

    private fun schedulePrefetch(now: Long) {
        if (prefetched || prefetchFailed || !options.preload || options.routes == "manual") return
        val media = current ?: return
        if (media.live || media.audio || media.cast != null || media.cacheId.isNotBlank() ||
            boosting || viewing.loopEnd > 0 || viewing.remaining == 1 ||
            !store.flag("next",true) || store.flag("private")) return
        val nextIndex = episodeOrder?.neighbor(media.index,1) ?: return
        val reserve = player.totalBufferedDuration
        val speed = player.playbackParameters.speed
        val complete = player.duration > 0 && player.duration - player.currentPosition <= reserve + 150L
        if (!complete && (adaptive.sequential || link.active)) {
            if (prefetch?.isActive == true) stopPrefetch()
            return
        }
        val isManaged = media.biliAccess != null || media.siteMedia != null || media.driveMedia != null ||
            media.cloudSource.isNotEmpty() || media.film.site == "bili" || media.film.site.length == 64 ||
            media.headers.isNotEmpty()
        val next = media.selectEpisode(media.line, nextIndex)
        if (isManaged) {
            val remaining = if (player.duration > 0) player.duration - player.currentPosition else Long.MAX_VALUE
            if (player.duration <= 0 || player.currentPosition < player.duration * .70 || remaining > 45_000L ||
                prefetch?.isCompleted == false || now - lastDisruption < 4500L) return
            val expectedKey = nextKey(next)
            if (preResolvedNext?.first == expectedKey) { prefetched = true; return }
            val catalog = CinemaData.catalog
            val site = catalog.find(next.film.site)
            if (site != null && (site.needsWindow("player", next.currentLine.name) ||
                    catalog.linkedCloud(store, site, next) != null)) return
            val revision = catalog.playbackRevision
            val key = selection
            prefetch = scope.launch {
                val resolved = try {
                    var headers: Map<String, Map<String, String>> = emptyMap()
                    val prepared = when {
                        media.film.site == "bili" -> BiliClient.resolve(store, next)
                        else -> catalog.preparePlayback(next, recoverEmpty = options.routes == "auto") { headers = it }
                    }
                    if (CloudShare.parse(prepared.episode.url) != null ||
                        MagnetStream.isMagnet(prepared.episode.url)) null
                    else prepared.copy(streamHeaders = headers)
                } catch (ex: CancellationException) { throw ex }
                catch (_: Exception) { null }
                ensureActive()
                if (resolved != null && WarmCache.eligible(resolved) && WarmCache.unmetered(this@PlaybackService)) {
                    runCatching {
                        val bytes = PrefixBudget.bytes(player.duration, player.currentPosition, reserve,
                            speed, bitrate, estimate, if (link.active) 1 else options.multiplier, now - lastDisruption)
                        if (bytes > 0) WarmCache.preload(this@PlaybackService, resolved, options, bytes, reserveChecked = true)
                    }
                }
                ensureActive()
                if (key == selection && current === media && !closing) {
                    if (resolved != null && catalog.playbackRevision == revision) {
                        preResolvedNext = Triple(expectedKey, revision, resolved)
                        prefetched = true
                    } else {
                        prefetchFailed = true
                    }
                }
            }
            return
        }
        val bytes = PrefixBudget.bytes(player.duration,player.currentPosition,reserve,
            speed,bitrate,estimate,if (link.active) 1 else options.multiplier,now-lastDisruption)
        if (bytes <= 0 || !WarmCache.unmetered(this)) {
            if (prefetch?.isActive == true) stopPrefetch()
            return
        }
        if (prefetch?.isCompleted == false) return
        if (!WarmCache.eligible(next) || next.episode.url == media.episode.url) return
        val key = selection
        prefetch = scope.launch {
            val result = try {
                WarmCache.preload(this@PlaybackService,next,options,bytes,reserveChecked=true)
            } catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { false }
            ensureActive()
            if (key == selection && current === media && !closing) {
                prefetched = result
                prefetchFailed = !result
            }
        }
    }

    private fun finishEpisode() {
        if (viewing.finishEpisode()) {
            player.pause()
            explanation = if (current?.audio == true) "已播完指定曲目" else "已播完指定集数"
        } else if (current?.queue != null) {
            val item = current ?: return
            val index = item.queue?.neighbor(item.film,1,automatic = true) ?: return
            playTrack(index)
        } else if (store.flag("next",true)) advance(1)
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = if (::session.isInitialized) session else null

    private fun canUseSoftware() = !recoveredDecoder && options.routes == "auto" && options.decoder != "soft" &&
        !options.tunnel && softwareAlternative.isNotEmpty() && decoderName.isNotEmpty() && softwareAlternative != decoderName

    private fun recoverNativeVideo(now: Long): Boolean {
        val native = ijk ?: return false
        val item = current ?: return false
        if (options.routes != "auto" || options.decoder == "soft" || attemptedEngine || !playing ||
            closing || buffering || seeking || videoHosts == 0 || !native.hasVideoOutput() || item.live ||
            item.audio || boosting || viewing.loopEnd > 0 || native.playbackParameters.speed != 1f ||
            !native.isCurrentMediaItemSeekable || native.duration - native.currentPosition < 6000 ||
            now - lastDisruption < 2200 || pendingVideo != null || recovery?.isActive == true ||
            native.trackSelectionParameters.overrides.isNotEmpty()) {
            nativeHealth.reset()
            return false
        }
        val mark = native.currentPosition
        if (!nativeHealth.observe(now,mark,native.totalBufferedDuration,native.sourceFps(),screenRate,native.fps()))
            return false
        attemptedEngine = true
        explanation = "画面持续掉帧，已切换到 EXO 继续播放"
        open(item.copy(start = mark),force = true,overrideEngine = "exo",recovering = true)
        return true
    }

    private fun recoverSlowVideo(): Boolean {
        val media = current
        val active = exo
        if (media == null || media.live || media.audio || active == null || !canUseSoftware() ||
            inputFormat?.let(PicturePolicy::intensive) == true ||
            !active.playWhenReady || !prepared || active.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            active.playbackState != Player.STATE_READY || active.surfaceSize.width <= 0 || active.surfaceSize.height <= 0 ||
            active.videoFormat?.drmInitData != null || (active.videoFormat?.frameRate ?: 0f) in 0f..9.99f) {
            if (!buffering || !player.playWhenReady || player.totalBufferedDuration < 5000) health.reset()
            return false
        }
        val frames = active.videoDecoderCounters?.renderedOutputBufferCount ?: return false
        if (frames < 48) { health.reset(); return false }
        val mark = active.currentPosition
        if (!health.observe(SystemClock.elapsedRealtime(), mark, frames, active.totalBufferedDuration, active.playbackParameters.speed))
            return false
        if (withoutEffects("画面负载较高，已优先保证播放流畅")) return true
        recoveredDecoder = true
        explanation = "画面持续卡顿，正在尝试 EXO 软解"
        open(media.copy(start = mark),true,"exo",recovering = true,playNow = active.playWhenReady)
        return true
    }

    private val ijkFormats = setOf(
        "rmvb", "rm", "wmv", "asf", "avi", "divx", "vob", "mpg", "mpeg", "flv", "f4v", "ape", "wma"
    )
    private fun prefersIjkFormat(item: Playback): Boolean {
        val url = item.episode.url.lowercase()
        if (url.startsWith("rtmp://") || url.startsWith("rtmps://")) return true
        val urlExt = url.substringBefore('?').substringBefore('#').substringAfterLast('/', "").substringAfterLast('.', "")
        if (urlExt in ijkFormats) return true
        val titleExt = item.episode.name.ifBlank { item.film.name }.substringAfterLast('.', "").lowercase()
        return titleExt in ijkFormats
    }
    private fun selectEngine(item: Playback, choice: String?) {
        val requested = PlaybackOptions.read(store)
        val autoIjk = choice == null && requested.engine == "exo" && prefersIjkFormat(item) &&
            item.film.site != "ephemeral:magnet" && item.audioStream.isBlank() &&
            item.cast == null && item.cacheId.isBlank() && !item.discImage
        val desired = choice ?: if (autoIjk) "ijk" else requested.engine
        val path = runCatching { URI(item.episode.url).path.orEmpty().lowercase() }.getOrDefault("")
        val reason = when {
            desired != "ijk" -> ""
            item.cast != null -> "电脑投屏使用 EXO，仅接收已确认的媒体"
            item.cacheId.isNotBlank() -> "离线自适应分片使用 EXO"
            item.film.site == "ephemeral:magnet" -> "磁力流媒体使用 EXO"
            item.audioStream.isNotBlank() -> "分离音轨同步播放使用 EXO"
            path.endsWith(".mpd") -> "DASH 多轨使用 EXO"
            item.publicOnly && path.endsWith(".m3u8") -> "公开目录的分片访问使用 EXO"
            path.endsWith(".m3u8") && (item.headers.keys.any { it.lowercase() !in listOf("user-agent","referer") } || !item.episode.url.web()) ->
                "受保护的 HLS 使用 EXO"
            else -> ""
        }
        val effective = requested.copy(engine = if (reason.isEmpty()) desired else "exo",
            decoder = if (recoveredDecoder && (desired == "exo" || reason.isNotEmpty())) "soft" else requested.decoder)
        if (reason.isNotEmpty()) explanation = reason
        else if (autoIjk) explanation = "已自动切换 IJK (FFmpeg) 适配当前格式"
        val nextPlan = CloudPlayback.adjustPlan(
            BufferPlan.choose(this, effective, item.live),
            CloudSettings.read(store),
            CloudPlayback.isCloud(store, item))
        // A previous EXO graph must never carry over from SDR to HDR or another title.
        if (options == effective && plan == nextPlan && (ijk != null) == (effective.engine == "ijk") &&
            (ijk != null || !effective.clarity && !effective.restoreColor)) return
        val previous = player
        val level = previous.volume
        previous.removeListener(listener)
        previous.stop()
        options = effective
        plan = nextPlan
        val replacement = if (options.engine == "ijk") IjkEngine(this).also { bandwidth = null; loadPolicy = null; picture = null } else buildExo()
        replacement.volume = level
        owned = replacement
        replacement.addListener(listener)
        transport.attach(replacement)
        previous.release()
        playing = false
        quality = Tracks.EMPTY
    }
    fun clearExplanation() { explanation = "" }

    private fun reopen(item: Playback, engine: String? = null, replacingVideo: Boolean = false) {
        val mark = handoffPosition(item)
        val running = player.playWhenReady
        // A manual DASH lock doesn't change the original URL. On an
        // audio-only or settings reopen retain the actual video rendition.
        val pinned = if (replacingVideo || sourceAutomatic || indexed == null || item.biliAccess == null ||
            item.historyKey != current?.historyKey || item.streams != current?.streams) null
            else feedback.showing?.takeIf { it in item.streams }
        open(item.copy(start = mark,stream=pinned?.url ?: item.stream),force = true,
            overrideEngine = engine,playNow = running,replacingVideo=replacingVideo)
    }

    /** Commit a successful account refresh only over the very same media
     * instance. Capture the clock here, never at the start of a QR handshake. */
    internal fun replaceBili(old: Playback, fresh: Playback): Boolean {
        val access = fresh.biliAccess ?: return false
        if (closing || current !== old || nextLookup?.isActive == true || recovery?.isActive == true ||
            old.biliAccess?.episodeId != access.episodeId || !access.signedIn || !access.usable(store) ||
            old.film !== fresh.film || old.index != fresh.index || old.line != fresh.line || ended) return false
        reopen(fresh,options.engine)
        explanation = "已更新本集画质和音质"
        return true
    }

    /** Re-resolve the signed Bili CDN URL after a 403 expiry while preserving
     * the current position, play state and any live caption session. */
    internal fun refreshBili(item: Playback): Boolean {
        if (closing || current !== item || biliRefreshing || recovery?.isActive == true ||
            nextLookup?.isActive == true || !BiliClient.refreshable(item) ||
            item.biliAccess?.usable(store) != true || store.flag("private")) return false
        val sessionId = selection
        val mark = handoffPosition(item)
        val running = player.playWhenReady
        biliRefreshing = true
        failure = ""
        buffering = true
        explanation = "正在刷新哔哩哔哩播放地址"
        recovery = scope.launch {
            try {
                val fresh = withTimeoutOrNull(18_000L) {
                    BiliClient.refreshPlayback(store,item.copy(start = mark))
                } ?: throw UserProblem("刷新播放地址超时，请重试")
                currentCoroutineContext().ensureActive()
                if (closing || sessionId != selection || current !== item) return@launch
                recovery = null
                biliRefreshing = false
                explanation = ""
                open(fresh,force = true,overrideEngine = options.engine,recovering = true,playNow = running)
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                if (sessionId == selection && current === item && !closing) {
                    recovery = null
                    biliRefreshing = false
                    buffering = false
                    explanation = ""
                    failure = ex.forUser()
                }
            } finally {
                if (sessionId == selection) biliRefreshing = false
            }
        }
        return true
    }

    /** Only an explicit quality in a verified live directory may be selected here.
     * Keep the current connection while the new FLV header is being checked. */
    internal fun changeLiveTier(item: Playback,tier: LiveTier,automatic: Boolean = false) {
        if (closing || current !== item || !item.live || tier !in item.liveTiers) return
        if (!canRecoverSite()) {
            feedback.failed(SystemClock.elapsedRealtime(),automatic,true)
            return
        }
        if (automatic) {
            if (!sourceAutomatic || streamSwitch?.isActive == true || !player.playWhenReady) return
        } else cancelStreamSwitch()
        if (tier.selected(item)) {
            if (!automatic) lockVideoTrack(item)
            return
        }
        val epoch = selection
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            val ready = try {
                withTimeoutOrNull(12_000) { CinemaData.catalog.prepareLiveTier(item,tier) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ensureActive()
            if (closing || current !== item || epoch != selection || ended || !canRecoverSite() ||
                recovery?.isActive == true || automatic && (!sourceAutomatic || !player.playWhenReady)) return@launch
            streamSwitch = null
            if (ready == null) {
                feedback.failed(SystemClock.elapsedRealtime(),automatic,true)
                return@launch
            }
            reopen(ready,options.engine)
            sourceAutomatic = automatic
        }
        preparingAuto = automatic
        streamSwitch = pending
        pending.start()
    }

    private fun accessCurrent(item: Playback) =
        item.biliAccess?.usable(store) != false && item.siteMedia?.usable(CinemaData.catalog) != false &&
            item.driveMedia?.usable(item) != false

    /** The list belongs to the last resolved episode. Do not re-query or reopen a stale drawer. */
    internal fun changeStream(item: Playback, choice: StreamChoice, automatic: Boolean = false) {
        if (closing || current!==item || item.resolvedIndex!=item.index || choice !in item.streams ||
            item.cast!=null || item.live || item.cacheId.isNotBlank()) return
        if (!automatic) cancelStreamSwitch()
        fun reject() = feedback.failed(SystemClock.elapsedRealtime(),automatic,true)
        if (!accessCurrent(item)) return reject()
        if (!automatic && lockIndexed(item,choice)) return
        if (visibleStream == choice.url) { if (!automatic) lockVideoTrack(item); return }
        val bili = item.film.site == "bili"
        val site = CinemaData.catalog.find(item.film.site)
        if (!bili && (site == null || !CinemaData.catalog.authorized(site))) return reject()
        if (!choice.url.web()) return reject()
        val publicScope = item.publicOnly || site?.publicOnly == true
        val catalog = CinemaData.catalog
        val proxy = catalog.ownsPlaybackProxy(choice.url,item.film.site)
        if ((publicScope || bili) && !Net.isPublicEndpoint(choice.url) && !proxy) return reject()
        if (automatic && (streamSwitch?.isActive == true || !sourceAutomatic)) return
        val headers = item.streamHeaders[choice.url] ?: playbackScopedHeaders(item.stream,choice.url,item.headers)
        val updated = item.copy(stream=choice.url,headers=headers,publicOnly=publicScope,manifest=null)
        // Leave the working source attached while probing a separate URL.
        // Only the final handover reads the clock. A manual lock wins every race.
        val epoch = selection
        val stamp = catalog.playbackRevision
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            val ready = try {
                withTimeoutOrNull(if (proxy) 16_000L else 6500L) {
                    if (proxy) catalog.prepareManifest(updated,requireAvailable=true)
                    else StreamWarmup.prepare(updated,options.agent)
                }
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ensureActive()
            if (closing || epoch != selection || current !== item || ended || nextLookup?.isActive == true ||
                stamp != catalog.playbackRevision || !accessCurrent(item) ||
                !bili && (site == null || catalog.find(site.hash) !== site || !catalog.authorized(site)) ||
                automatic && (!sourceAutomatic || !player.playWhenReady || seeking)) return@launch
            streamSwitch = null
            if (ready == null) {
                feedback.failed(SystemClock.elapsedRealtime(),automatic,true)
                return@launch
            }
            if (!automatic) lockVideoTrack(item)
            reopen(ready,options.engine,replacingVideo=true)
        }
        preparingAuto = automatic
        streamSwitch = pending
        pending.start()
    }

    /** Switches the separated audio rendition at the current position without changing player engine. */
    internal fun changeAudioStream(item: Playback, choice: StreamChoice) {
        if (closing || current !== item || !accessCurrent(item) || item.resolvedIndex != item.index || choice !in item.audioStreams ||
            item.audioStream == choice.url || item.cast != null || item.live || item.cacheId.isNotBlank()) return
        val owner = item.biliAccess?.owner
        if (owner != null && (CinemaData.catalog.find(owner.hash) !== owner || !CinemaData.catalog.authorized(owner))) return
        if (!choice.url.web() || !Net.isPublicEndpoint(choice.url) && !CinemaData.catalog.ownsPlaybackProxy(choice.url,item.film.site)) return
        reopen(item.copy(audioStream = choice.url), "exo")
    }

    fun changeEngine(engine: String) {
        val item = current ?: return
        if (closing || engine !in setOf("exo","ijk")) return
        store.put("engine",engine)
        reopen(item)
    }

    private fun clearPendingVideo() {
        pendingVideo = null
        ijk?.reconfigureOnPlay(null)
    }

    private fun updateVideo(item: Playback, next: PlaybackOptions) {
        val native = ijk
        clearPendingVideo()
        val format = inputFormat
        if (next == options.copy(clarity=next.clarity) && pictureRoute != PictureRoute.CLARITY &&
            (native != null || format != null && format.width > 0 && format.height > 0 &&
                !PicturePolicy.fits(format.width,format.height))) {
            // Persist the preference for smaller sources without interrupting this one.
            options = next
        } else if (next == options.copy(rendering = next.rendering) && (native == null || options.surface == next.surface)) {
            // EXO can attach its renderer to the new output without reopening.
            options = next
        } else if (native != null && !item.audio && prepared && !native.playWhenReady &&
            native.playbackState == Player.STATE_READY && failure.isEmpty()) {
            pendingVideo = next
            val id = selection
            native.reconfigureOnPlay {
                if (!closing && selection == id && current === item && native === player && native.playWhenReady)
                    reopen(item,options.engine)
            }
        } else reopen(item,options.engine)
    }

    /** An old drawer may finish a click after automatic next or route recovery. Never
     * reopen that episode or switch away from the engine that recovered this one. */
    internal fun changeVideoOption(item: Playback, key: String, value: String) {
        if (closing || current !== item || item.audio) return
        val desired = pendingVideo ?: options
        val next = when (key) {
            "decoder" -> if (value in setOf("hardware","soft","auto")) desired.copy(decoder=value) else return
            "render" -> if (value == "surface" || value == "texture") desired.copy(rendering=value) else return
            "clarity" -> desired.copy(clarity=value.toBooleanStrictOrNull() ?: return)
            "restoreColor" -> desired.copy(restoreColor=value.toBooleanStrictOrNull() ?: return)
            else -> return
        }
        store.put(key,value)
        if (next != desired) updateVideo(item,next)
    }

    internal fun toggleHls(item:Playback,enabled:Boolean) {
        if (closing || current !== item || !hlsEditable || enabled==options.cleanHls) return
        store.put(HlsPlayback.KEY,enabled)
        reopen(item,options.engine)
    }

    /** Never skip based on a duration or a different URL alone. Only a
     * confirmed user action in this exact, currently playing occurrence. */
    internal fun skipRepeat(item:Playback, span:HlsBreak):Boolean {
        if (closing || current !== item || !prepared || rollingWindow || ended || !player.isCurrentMediaItemSeekable ||
            hlsTimeline?.suggestions?.contains(span)!=true || player.currentPosition !in span) return false
        seekFromUser(span.endMs)
        return true
    }

    fun applyOptions() {
        val item = current ?: return
        val next = PlaybackOptions.read(store)
        if (closing) return
        if (next == options.copy(decoder=next.decoder,rendering=next.rendering) ||
            next == options.copy(clarity=next.clarity)) updateVideo(item,next)
        else reopen(item)
    }
    private fun canRecoverSite(): Boolean {
        val site = recoverySite ?: return false
        val catalog = CinemaData.catalog
        return catalog.playbackRevision == recoveryRevision && catalog.find(site.hash) === site && catalog.authorized(site)
    }

    private fun attemptRecovery(item: Playback, error: PlaybackException): Boolean {
        if (closing || options.routes == "manual" || recovery?.isActive == true || item.cacheId.isNotEmpty()) return false
        val reason = error.errorCode / 1000
        val position = handoffPosition(item)
        val sessionId = selection
        val nextEngine: String?
        val next: Playback
        val detail: String
        val wait: Long
        val status = generateSequence<Throwable>(error) { it.cause }.take(12).filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode
        if (generateSequence<Throwable>(error) { it.cause }.take(12).any { it is javax.net.ssl.SSLException || it is SecurityException } ||
            reason == 6 || error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION) return false
        if ((reason == 2 || status != null) && options.routes == "auto" && item.episode.url.web()) {
            val currentChoice = item.streams.firstOrNull { it.url == item.stream }
                ?: item.streams.firstOrNull { it.url == item.episode.url }
            val backup = currentChoice?.backupUrls.orEmpty().firstOrNull { url ->
                url != item.stream && url !in failedBackupUrls && url.web() &&
                    (!item.publicOnly || Net.isPublicEndpoint(url)) &&
                    (item.biliAccess == null || BiliClient.permittedMedia(url))
            }
            if (backup != null) {
                failedBackupUrls += item.stream
                failedBackupUrls += backup
                val updatedStreams = item.streams.map { choice ->
                    if (choice === currentChoice) choice.copy(url = backup, backupUrls = choice.backupUrls.filter { it != backup } + item.stream)
                    else choice
                }
                val switched = item.copy(stream = backup, start = position, streams = updatedStreams)
                explanation = "主地址异常，正在切换备用 CDN"
                buffering = true
                recovery = scope.launch {
                    delay(200)
                    if (sessionId == selection && current == item && !closing) {
                        recovery = null
                        open(switched, true, options.engine, true, playNow = player.playWhenReady)
                    }
                }
                return true
            }
        }
        if (status in setOf(401,403,407,451)) return false
        when {
            reason in 3..4 && !hlsBypass && hlsTimeline?.cuts?.isNotEmpty()==true -> {
                hlsBypass=true
                next=item.copy(start=hlsTimeline!!.toOriginal(position),savedDuration=0L)
                nextEngine="exo"
                detail="净化后无法解码，已恢复本集原始清单"
                wait=0
            }
            reason == 2 && !retriedOpen && item.episode.url.web() && (status == null || status >= 500 || status == 408) -> {
                retriedOpen = true
                next = item.copy(start = position)
                detail = "网络中断，正在重新连接"
                nextEngine = options.engine
                wait = 1600
            }
            reason == 4 && canUseSoftware() && error is ExoPlaybackException && error.rendererFormat?.sampleMimeType?.startsWith("video/") == true -> {
                recoveredDecoder = true
                next = item.copy(start = position)
                nextEngine = "exo"
                detail = "硬件解码异常，正在尝试 EXO 软解"
                wait = 180
            }
            (reason in 3..4 || ijk != null && reason == 2) && !attemptedEngine && options.routes == "auto" -> {
                attemptedEngine = true
                next = item.copy(start = position)
                nextEngine = if (ijk != null) "exo" else "ijk"
                detail = "当前内核未能播放，尝试 ${nextEngine.uppercase()}"
                wait = 180
            }
            options.routes == "auto" -> {
                if (!item.live && !canRecoverSite()) return false
                next = item.nextRecovery(recoverySite,attempted,position) ?: return false
                nextEngine = null
                detail = "同集换线 · ${next.currentLine.name}"
                wait = 420
            }
            else -> return false
        }
        explanation = detail
        buffering = true
        recovery = scope.launch {
            delay(wait)
            if (sessionId == selection && current == item && !closing) {
                try {
                    var headers: Map<String, Map<String, String>> = emptyMap()
                    val prepared = if (next.line != item.line && !item.live) {
                        if (!canRecoverSite()) throw UserProblem("仓库或授权已变化，请重新选择片源")
                        val alternative = CinemaData.catalog.preparePlayback(next,recoverEmpty=true) { headers = it }
                        if (!alternative.episode.url.web() || CloudShare.parse(alternative.episode.url) != null)
                            throw UserProblem("请手动选择可用线路")
                        alternative
                    } else next
                    val target = if (next.line != item.line) prepared.copy(streamHeaders = headers) else prepared
                    ensureActive()
                    if (selection == sessionId && current == item && !closing) {
                        recovery = null
                        open(target,true, nextEngine,true, playNow = player.playWhenReady)
                    }
                } catch (ex: CancellationException) { throw ex }
                catch (ex: Exception) {
                    if (selection == sessionId && !closing) { buffering = false; failure = ex.forUser() }
                }
            }
        }
        return true
    }
    private var beforeCastLevel: Float? = null
    private fun restoreLocalLevel() {
        beforeCastLevel?.let { player.volume = it }
        beforeCastLevel = null
    }
    fun open(item: Playback, force: Boolean = false, overrideEngine: String? = null,
             recovering: Boolean = false, playNow: Boolean = true, replacingVideo: Boolean = false) {
        if (closing || !force && current == item && player.mediaItemCount > 0) return
        if (!accessCurrent(item)) {
            failure = when {
                item.driveMedia != null -> "网盘账号已变化，请重新选择文件"
                item.siteMedia != null -> "站点账号授权已变化，请重新选择本集"
                else -> "哔哩哔哩账号已变化，请重新选择本集"
            }
            return
        }
        val historyMs = when {
            force && current?.historyKey == item.historyKey && prepared && player.duration>0 -> player.duration
            recovering && current?.historyKey == item.historyKey && hlsBypass -> 0L
            else -> item.savedDuration
        }
        if (!recovering || current?.episode?.url!=item.episode.url) {
            hlsBypass=false
            skipIndex=false
        }
        indexed = null
        preparedIndex = false
        nativeAnnounced = false
        hlsTimeline=null
        hlsEditable=false
        biliBlocked = null
        clearEpisodePrompt()
        videoOutput?.cancel()
        videoOutput = null
        clearPendingVideo()
        endBoost()
        persist()
        recovery?.cancel(); recovery = null
        biliRefreshing = false
        pictureRetry?.cancel(); pictureRetry = null
        nativeSurface = nativeSurface && current?.episode?.url == item.episode.url && current?.historyKey == item.historyKey
        inputFormat = null
        pictureRoute = PictureRoute.DIRECT
        stopPrefetch()
        prefetchFailed = false
        prefetched = false
        if (!recovering) {
            explanation = ""
            attempted.clear()
            failedBackupUrls.clear()
            preResolvedNext = null
            recoverySite = if ((item.live && item.liveTiers.isEmpty()) || item.audio || item.cacheId.isNotEmpty() || item.cast != null) null
                else CinemaData.catalog.find(item.film.site)
            recoveryRevision = CinemaData.catalog.playbackRevision
            retriedOpen = false
            attemptedEngine = false
            recoveredDecoder = false
            omitEffects = false
            stalls = 0
            biliRefreshTried = false
        }
        attempted += item.unavailableLines
        attempted += item.line
        health.reset()
        checkedMime = ""
        softwareAlternative = ""
        val sessionSpeed = if (force && current?.historyKey == item.historyKey ||
            item.queue != null && item.queue.session == current?.queue?.session) player.playbackParameters.speed else null
        val firstCast = item.cast != null && item.film.identity != current?.film?.identity
        val priorTracks = if (force && current?.episode?.url == item.episode.url &&
            current?.historyKey == item.historyKey) exo?.trackSelectionParameters else null
        if (item.cast == null) restoreLocalLevel()
        val continuing = force && current?.film?.identity == item.film.identity && current?.line == item.line &&
            current?.index == item.index && current?.streams == item.streams && current?.currentLine == item.currentLine
        val old = current
        if (!recovering || old?.episode?.url != item.episode.url) rangeRestricted = false
        val liveChange = old != null && old.live && item.live && old.film === item.film &&
            old.liveTiers.isNotEmpty() && old.liveTiers == item.liveTiers &&
            old.liveTiers.any { it.selected(item) && !it.selected(old) }
        val shown = feedback.showing
        val videoChange = replacingVideo && old != null && old.historyKey == item.historyKey && old.index == item.index &&
            old.line == item.line && old.streams == item.streams &&
            (shown?.url ?: old.episode.url) != item.episode.url && old.streams.any { it.url == item.stream }
        val changing = force && !recovering && (liveChange || videoChange)
        fallbackStream = old?.takeIf { changing }?.let {
            if (it.biliAccess != null && shown != null && shown in it.streams) it.copy(stream=shown.url) else it
        }
        feedback.begin(continuing || changing || restoringStream,changing,restoringStream)
        restoringStream = false
        val oldAdaptive = options.adaptive
        stopSampling()
        selectEngine(item,overrideEngine)
        if (firstCast) {
            if (beforeCastLevel == null) beforeCastLevel = player.volume
            player.volume = requireNotNull(item.cast).level.coerceIn(0,100) / 100f
        }
        if (ijk != null || exo?.videoFormat == null) decoderName = ""
        bitrate = 0
        waitingSince = 0
        buffering = false
        if (liveCaptionsReset(old,item)) captions.stop()
        nextLookup?.cancel()
        selection++
        prepared = false
        seeking = false
        lastSaved = -1
        failure = ""
        ended = false
        retried = false
        rollingWindow = false
        if (current?.film?.identity != item.film.identity) releaseMagnet()
        viewing.open(item,store,force)
        episodeOrder = orderFor(item)
        current = item
        startSampling(item,continuing && options.adaptive == oldAdaptive)
        PlaybackHealth.open(exo != null,item.live,item.audio,recovering,store.flag("private"))
        val cloud = CloudPlayback.isCloud(store, item)
        val accel = CloudSettings.read(store)
        val lowerPath = runCatching { URI(item.episode.url).path.orEmpty().lowercase() }.getOrDefault("")
        // Neither old signed URLs nor their outstanding reads belong to this selection.
        cloudProxy?.clearRoutes()
        val dav = DavTransport.parallel(item, accel)
        val useCloudProxy = (cloud && accel.enabled || dav) && item.episode.url.web() && !item.discImage &&
            item.manifestMime() == null && item.driveMedia?.preview != true && item.audioStream.isBlank() &&
            !item.live && item.cacheId.isBlank() && !lowerPath.endsWith(".m3u8") && !lowerPath.endsWith(".mpd")
        val playUri = if (useCloudProxy) {
            runCatching {
                getCloudProxy().register(
                    item.episode.url,
                    if (dav) item.headers + ("User-Agent" to MediaNetwork.effectiveUserAgent(item.headers,options.agent))
                        else item.headers,
                    accel,
                    item.episode.name.ifBlank { item.film.name },
                    chunkBytesOverride = if (dav) DavTransport.blockSize(accel,options.multiplier) else null,
                    davRoot = if (dav) item.davRoot else "",
                    publicOnly = item.publicOnly,
                    drive = item.takeIf { it.driveMedia != null }
                )
            }.getOrDefault(item.episode.url)
        } else item.episode.url
        val mediaMeta = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.film.actor.ifBlank { "流光影院" })
            .apply {
                val art = item.film.picture.ifBlank { item.film.wide }
                if (art.web()) setArtworkUri(android.net.Uri.parse(art))
            }.build()
        val media = MediaItem.Builder().setMediaId(item.historyKey).setUri(playUri).setMimeType(item.manifestMime(playUri))
            .setStreamKeys(item.cachedTracks.map { androidx.media3.common.StreamKey(it.first,it.second,it.third) })
            .setMediaMetadata(mediaMeta).build()
        manifestProbe = null
        val origin = when {
            item.discImage -> DiscSource.forPlayback(this,item,options.agent)
            item.film.site == "ephemeral:magnet" -> MagnetStream.source(item.film.id)
            item.cacheId.isNotBlank() -> Offline.source(this,item.cacheId)
            useCloudProxy && playUri != item.episode.url -> getCloudProxy().dataSourceFactory()
            item.episode.url.web() -> {
                if (exo != null) manifestProbe = ManifestProbe.forItem(item,CinemaData.catalog)
                if (options.preload && !store.flag("private") && WarmCache.eligible(item))
                    WarmCache.source(this,item,options.agent,manifestProbe)
                else MediaNetwork.source(item,options.agent,probe=manifestProbe)
            }
            else -> DefaultDataSource.Factory(this)
        }
        val data = ongoing?.attach(origin) ?: origin
        // Wait for a known duration before seeking to an opening mark. An intro
        // longer than a short clip must not immediately end that clip.
        val mark = item.start.coerceAtLeast(0L)
        val speed = if (item.live || firstCast) 1f else (sessionSpeed ?: store.string("speed").toFloatOrNull() ?: 1f).coerceIn(.25f, 3f)
        when (val active = player) {
            is IjkEngine -> active.open(media,item,options,plan,data,mark)
            is ExoPlayer -> {
                watchFrames(active,item)
                val session = link
                val retry = StreamRetry { session.active }
                val factory = DefaultMediaSourceFactory(data).setLoadErrorHandlingPolicy(retry)
                val ticket=selection
                hlsEditable = HlsPlayback.eligible(item) && (item.manifestMime(playUri)==MimeTypes.APPLICATION_M3U8 ||
                    lowerPath.endsWith(".m3u8") && item.manifestMime(playUri)==null)
                val hls=if (!hlsEditable || hlsBypass || !options.cleanHls && historyMs<=0) null
                else HlsPlayback(options.cleanHls,historyMs) { timeline ->
                    scope.launch {
                        if (ticket!=selection || closing || current !== item) return@launch
                        hlsTimeline=timeline
                        if (timeline.breaks>0) explanation=timeline.notice
                    }
                }
                val source = runCatching {
                    val dash = if (!skipIndex) IndexedVideo.build(item,!sourceAutomatic || options.color == "hdr") else null
                    if (dash != null) {
                        // Keep explicit SDR quality and auto on one segment
                        // timeline from first play. Explicit HDR/DV stays direct.
                        if (!sourceAutomatic) videoSwitch.pinIndexed(requireNotNull(dash.idFor(item.stream)))
                        indexed = dash
                        val video = dash.source(data,media,retry)
                        if (item.audioStream.isBlank()) video else {
                            val audio = MediaItem.Builder().setMediaId(item.historyKey+":audio").setUri(item.audioStream).build()
                            MergingMediaSource(video,factory.createMediaSource(audio))
                        }
                    } else if (hls!=null) HlsMediaSource.Factory(data)
                        .setLoadErrorHandlingPolicy(retry).setPlaylistParserFactory(hls).createMediaSource(media)
                    else if (item.audioStream.isNotBlank() && item.cacheId.isBlank() && !item.live) {
                        val audioMedia = MediaItem.Builder()
                            .setMediaId(item.historyKey + ":audio")
                            .setUri(item.audioStream)
                            .build()
                        MergingMediaSource(factory.createMediaSource(media), factory.createMediaSource(audioMedia))
                    } else factory.createMediaSource(media)
                }.getOrElse {
                    player.clearMediaItems()
                    failure = "无法打开该媒体，请尝试其他线路"
                    return
                }
                active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                    .clearOverrides()
                    .setForceHighestSupportedBitrate(indexed == null && if (priorTracks != null && oldAdaptive == options.adaptive)
                        priorTracks.forceHighestSupportedBitrate else !options.adaptive && !sourceAutomatic)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT,
                        priorTracks?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true)
                    .apply { priorTracks?.overrides?.values?.forEach { addOverride(it) } }.build()
                when {
                    item.live || mark == 0L -> active.setMediaSource(source)
                    source is HlsMediaSource || source is DashMediaSource ->
                        active.setMediaSource(OnDemandResume(source,mark,hls))
                    else -> active.setMediaSource(source,mark)
                }
                // A foreground video should be configured against the visible output.
                // Do not hop from a placeholder to the real surface while the codec starts.
                if (videoHosts > 0 && !item.audio && active.surfaceSize.width <= 0 && active.playbackState == Player.STATE_IDLE) {
                    val ready = CompletableDeferred<Unit>()
                    videoOutput = ready
                    val id = selection
                    scope.launch {
                        // Do not wedge playback if the activity is backgrounded before its first layout.
                        withTimeoutOrNull(1200) { ready.await() }
                        yield()
                        if (videoOutput === ready && id == selection && !closing && active === owned) {
                            videoOutput = null
                            if (active.playbackState == Player.STATE_IDLE && active.playerError == null) active.prepare()
                        }
                    }
                } else active.prepare()
            }
        }
        player.setPlaybackSpeed(speed)
        player.playWhenReady = playNow && !(firstCast && item.cast?.paused == true)
        transport.refresh()
    }
    private fun orderFor(item: Playback): EpisodeOrder? =
        if (item.live || item.queue != null || item.cacheId.isNotBlank()) null
        else store.episodeOrders.get(item.film,item.line)

    fun refreshEpisodeOrder(identity: String) {
        val media = current?.takeIf { it.film.identity == identity && !closing } ?: return
        val next = orderFor(media)
        if (episodeOrder === next) return
        nextLookup?.cancel()
        nextLookup = null
        clearEpisodePrompt()
        stopPrefetch()
        prefetched = false
        prefetchFailed = false
        episodeOrder = next
        transport.refresh()
    }

    fun canAdvance(delta: Int): Boolean {
        val item = current ?: return false
        if (item.live || item.cacheId.isNotEmpty() || closing) return false
        return item.queue?.let { it.songs.size > 1 && it.neighbor(item.film,delta) != null }
            ?: (episodeOrder?.neighbor(item.index,delta) != null)
    }

    fun skipFromController(delta: Int) {
        if (canAdvance(delta)) advance(delta)
    }

    fun playTrack(index: Int) {
        val item = current ?: return
        val next = item.queue?.track(index) ?: return
        open(next,force = next.historyKey == item.historyKey)
    }

    fun order(next: QueueOrder) {
        val item = current ?: return
        val queue = item.queue ?: return
        current = item.copy(queue = queue.withOrder(next,item.film))
        store.put("musicOrder",next.name)
        transport.refresh()
    }

    fun advance(delta: Int): Boolean {
        val item = current ?: return false
        if (item.queue != null) {
            val next = item.queue.neighbor(item.film,delta) ?: return false
            playTrack(next)
            return true
        }
        val target = episodeOrder?.neighbor(item.index,delta) ?: return false
        val next = item.selectEpisode(item.line, target)
        if (delta == 1) {
            val cached = preResolvedNext
            if (cached != null) {
                preResolvedNext = null
                if (cached.first == nextKey(next) && cached.second == CinemaData.catalog.playbackRevision && accessCurrent(cached.third)) {
                    open(cached.third)
                    return true
                }
            }
        }
        if (item.film.site == "bili" || item.film.site.length == 64) {
            if (nextLookup?.isActive == true) return true
            clearEpisodePrompt()
            val sessionId = selection
            val catalog = CinemaData.catalog
            val site = catalog.find(next.film.site)
            val revision = catalog.playbackRevision
            fun defer(issue: SitePlaybackInteractionException? = null, share: String? = null) {
                if (selection != sessionId || current !== item || closing) return
                if (site == null || issue != null && issue.site !== site || catalog.find(site.hash) !== site ||
                    !catalog.authorized(site) || revision != catalog.playbackRevision) {
                    explanation = "站点已变化，请重新选择剧集"
                    return
                }
                player.pause()
                explanation = "下一集需要确认，请回到播放页"
                pendingEpisode = EpisodePrompt(item,next,site,revision,issue,share)
            }
            nextLookup = scope.launch {
                var preparedMagnet: Playback? = null
                try {
                    if (site != null && catalog.linkedCloud(store,site,next) != null) {
                        defer()
                        return@launch
                    }
                    var headers: Map<String, Map<String, String>> = emptyMap()
                    val directFile = site != null && catalog.hostFilesFirst(site) &&
                        (MagnetStream.isMagnet(next.episode.url) || CloudShare.parse(next.episode.url) != null) &&
                        !catalog.componentFirst(site,next.episode.url)
                    val prepared = when {
                        item.film.site == "bili" -> BiliClient.resolve(store,next)
                        directFile -> next
                        else -> catalog.preparePlayback(next,recoverEmpty=options.routes=="auto") { headers = it }
                    }
                    ensureActive()
                    if (CloudShare.parse(prepared.episode.url) != null) {
                        defer(share=prepared.episode.url)
                        return@launch
                    }
                    val resolved = prepared.copy(streamHeaders = headers)
                    val stream = if (MagnetStream.isMagnet(resolved.episode.url)) {
                        MagnetStream.open(this@PlaybackService, resolved.episode.url, resolved.film.name, resolved.film.picture)
                            .also { preparedMagnet = it }
                    } else resolved
                    ensureActive()
                    if (selection == sessionId) {
                        nextLookup = null
                        open(stream)
                        preparedMagnet = null
                    }
                } catch (issue: SitePlaybackInteractionException) {
                    ensureActive()
                    defer(issue)
                } catch (ex: Exception) {
                    if (ex !is CancellationException && selection == sessionId) {
                        biliBlocked = next.takeIf { ex is BiliPermissionProblem }
                        failure = ex.forUser()
                    }
                } finally {
                    // A cancelled or superseded magnet preparation must not leave a
                    // disposable session/temp directory behind.
                    preparedMagnet?.takeIf { it !== current }?.film?.let { MagnetStream.close(it.id) }
                }
            }
        } else open(next)
        return true
    }
    fun handoffPosition() = current?.let { handoffPosition(it) } ?: 0L
    private fun handoffPosition(item: Playback): Long {
        // Changing rendition can beat the decoder's first position callback.
        // Read the intent without consuming it: open() still saves the old item.
        val pending = userSeeks.current?.takeIf { current?.historyKey == item.historyKey }
            ?.targetFor(selection,store.historyGrantRevision,store.siteAccountRevision.value)
        return item.handoffPosition(pending ?: player.currentPosition,prepared,rollingWindow)
    }
    fun retry() = current?.let { open(it.copy(start = handoffPosition()), true) }
    internal fun seekFromUser(position: Long) {
        if (rangeRestricted) return
        withUserSeek(position) { player.seekTo(position) }
    }

    internal fun <T> withUserSeek(position: Long, perform: () -> T): T {
        seekRecord?.cancel()
        seekRecord = null
        userSeeks.clear()
        val id = selection
        val item = current
        val grant = store.historyGrantRevision
        val account = store.siteAccountRevision.value
        val duration = owned?.duration ?: 0L
        val eligible = item != null && !closing && prepared && !rollingWindow &&
            position >= 0 && owned?.isCurrentMediaItemSeekable == true &&
            UserSeekProgress.eligible(item,LinkService.sendingProgress,DeviceSync.selected(store),store.flag("private")) &&
            accessCurrent(item)
        val result = perform()
        if (eligible && id == selection && !closing && prepared && item === current) {
            val target = if (duration > 0L) position.coerceAtMost(duration) else position
            val ticket = userSeeks.begin(id,target,grant,account,result as? java.util.concurrent.Future<*>)
            seekRecord = scope.launch {
                delay(180)
                if (ticket === userSeeks.current) {
                    seekRecord = null
                    persistProgress()
                }
            }
        }
        return result
    }

    fun persist() = persistProgress()
    private fun persistProgress(periodic: Boolean = false) {
        val ticket = userSeeks.current
        if (periodic && ticket != null) return
        if (ticket != null) {
            seekRecord?.cancel()
            seekRecord = null
        }
        val item = current
        if (owned == null || item == null || closing || !prepared || rollingWindow ||
            ticket != null && !accessCurrent(item)) {
            userSeeks.clear()
            return
        }
        val position = player.currentPosition
        val duration = player.duration
        // Account changes and revocations use this same lock. A successful
        // validation must still be current when we actually update history.
        val widgets = synchronized(store) {
            val target = if (ticket == null) null else
                userSeeks.take(ticket,selection,store.historyGrantRevision,store.siteAccountRevision.value) ?: return
            if (store.flag("private")) return
            val pos = ProgressSchedule.positionToSave(position,lastSaved,ended,target) ?: return
            val refresh = !periodic || lastSaved < 0L || pos / 10_000L != lastSaved / 10_000L
            store.record(item, pos, duration, if (item.audio) null else viewing.timing.completed(pos,duration))
            lastSaved = pos
            lastSavedAt = SystemClock.elapsedRealtime()
            refresh
        }
        if (widgets) runCatching { CinemaWidgets.updateAll(this) }
    }
    private fun releaseMagnet() {
        current?.film?.takeIf { it.site == "ephemeral:magnet" }?.let { MagnetStream.close(it.id) }
    }
    fun end() {
        if (closing) return
        videoOutput?.cancel()
        videoOutput = null
        clearPendingVideo()
        persist()
        prepared = false
        captions.stop()
        nextLookup?.cancel()
        selection++
        stopSampling()
        variants = emptyList()
        variant = null
        releaseMagnet()
        manifestProbe = null
        cloudProxy?.clearRoutes()
        prefetch?.cancel(); recovery?.cancel(); pictureRetry?.cancel()
        endBoost()
        viewing.cancelTimer()
        viewing.resetLoop()
        episodeOrder = null
        biliBlocked = null
        clearEpisodePrompt()
        hlsTimeline=null
        hlsEditable=false
        indexed = null
        fallbackStream = null
        rangeRestricted = false
        biliRefreshing = false
        biliRefreshTried = false
        feedback.begin(false,false)
        current = null
        rollingWindow = false
        PlaybackHealth.end()
        player.stop()
        exo?.clearMediaItems()
        restoreLocalLevel()
        FocusIslandNotifier.cancelPlaybackIsland(this)
        runCatching { CinemaWidgets.updateAll(this) }
        stopSelf()
    }
    private inner class CinemaNotificationProvider : MediaNotification.Provider {
        private val base = DefaultMediaNotificationProvider(
            this@PlaybackService,
            DefaultMediaNotificationProvider.NotificationIdProvider { 1001 },
            NotificationChannels.MEDIA,
            R.string.app_name
        ).apply { setSmallIcon(R.drawable.notification) }
        override fun createNotification(
            session: MediaSession,
            mediaButtonPreferences: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            callback: MediaNotification.Provider.Callback
        ): MediaNotification {
            // Keep the standard Media3 MediaStyle notification untouched so HyperOS and Android
            // render their own native media Super Island / media controls for video & audio playback.
            return base.createNotification(session, mediaButtonPreferences, actionFactory, callback)
        }
        override fun handleCustomCommand(session: MediaSession, command: String, extras: android.os.Bundle): Boolean =
            base.handleCustomCommand(session, command, extras)
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!::session.isInitialized) return
        if (!player.playWhenReady || current?.audio != true && store.string("backgroundMode") != "audio") end()
    }
    override fun onDestroy() {
        if (!::session.isInitialized) { scope.cancel(); super.onDestroy(); return }
        stopSampling()
        PlaybackHealth.end()
        persist()
        releaseMagnet()
        cloudProxy?.stop()
        cloudProxy = null
        captions.stop()
        preResolvedNext = null
        closing = true
        FocusIslandNotifier.cancelPlaybackIsland(this)
        videoOutput?.cancel()
        videoOutput = null
        instance.compareAndSet(this, null)
        scope.cancel()
        player.removeListener(listener)
        session.release()
        player.release()
        super.onDestroy()
    }
}
