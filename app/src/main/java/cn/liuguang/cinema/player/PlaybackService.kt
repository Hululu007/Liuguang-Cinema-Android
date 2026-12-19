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
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.widget.CinemaWidgets
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** Applies the local cloud acceleration settings to playback buffering and connections. */
internal object CloudPlayback {
    fun isCloud(store: Vault, item: Playback): Boolean {
        if (!item.film.site.startsWith("server:")) return false
        val account = Account.read(store).firstOrNull { it.source == item.film.site } ?: return false
        return account.type !in setOf(Provider.DAV, Provider.JELLY, Provider.EMBY)
    }
    fun adjustPlan(base: BufferPlan, config: CloudSettings.Accel, cloud: Boolean): BufferPlan {
        if (!cloud || !config.enabled) return base
        val extra = minOf(CloudRangeProxy.MAX_WINDOW.toLong(),
            config.threads.coerceIn(1,6).toLong() * config.chunkMb.coerceIn(1,8) * 1024 * 1024)
        val bytes = (base.bytes.toLong() + extra).coerceAtMost(96L * 1024 * 1024).toInt()
        val ceiling = (base.ceiling.toLong() + extra).coerceAtMost(128L * 1024 * 1024).toInt().coerceAtLeast(bytes)
        return base.copy(bytes = bytes, ceiling = ceiling)
    }
    /** Bounds simultaneous upstream media connections for cloud links. */
    fun limiter(config: CloudSettings.Accel): okhttp3.Interceptor? {
        if (!config.enabled) return null
        val permits = java.util.concurrent.Semaphore(config.threads.coerceIn(1, 6), true)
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
    private var adaptive = AdaptiveQuality()
    private val livePressure = LivePressure()
    private var sampleListener: androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener? = null
    private var variants = emptyList<StreamChoice>()
    private var variant: StreamChoice? = null
    private var audioRate = 0L
    internal var sourceAutomatic by mutableStateOf(false)
        private set
    internal val canAdaptSource get() = exo != null &&
        ((variants.size > 1 && variant != null) || current?.liveTiers?.isNotEmpty() == true)

    private var streamSwitch: Job? = null
    private fun cancelStreamSwitch() {
        streamSwitch?.cancel()
        streamSwitch = null
    }

    private fun stopSampling() {
        cancelStreamSwitch()
        sampleListener?.let { bandwidth?.removeEventListener(it) }
        sampleListener = null
    }

    private fun startSampling(media: Playback, continuing: Boolean) {
        livePressure.reset()
        if (!continuing) {
            delivery = DeliveryMeter()
            adaptive = AdaptiveQuality()
            sourceAutomatic = options.adaptive &&
                (media.film.site != "bili" || store.string("bili.quality","auto") == "auto")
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
        val step = adaptive.next(now,delivery.read(now),active.totalBufferedDuration,active.playbackParameters.speed,
            buffering,sourceAutomatic && canAdaptSource && active.isCurrentMediaItemSeekable &&
                (active.duration <= 0 || active.duration-active.currentPosition > 8000),
            variant,bitrate,audioRate,variants) ?: return false
        changeStream(media,step,automatic=true)
        if (current === media) return false
        explanation = "自动画质 · ${step.name}"
        return true
    }

    internal fun automaticStream(item: Playback) {
        if (current !== item || closing || !canAdaptSource) return
        cancelStreamSwitch()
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
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var ended by mutableStateOf(false)
        private set
    var quality by mutableStateOf(Tracks.EMPTY)
        private set
    private var lastSaved = -1L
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
    private fun getCloudProxy(): CloudRangeProxy = cloudProxy ?: CloudRangeProxy().also { cloudProxy = it }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            adaptive.interrupted()
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
                seeking = player.playbackState == Player.STATE_BUFFERING
            stopPrefetch()
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            adaptive.interrupted()
            stopPrefetch()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            health.reset()
            if (!playWhenReady) {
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
        override fun onPlayerError(error: PlaybackException) {
            if (retryManifest(error)) return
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
            failure = when (error.errorCode / 1000) {
                2 -> if (item.cacheId.isNotBlank()) "离线分片不完整，请重新下载" else "未能读取媒体，请检查网络、登录状态或文件权限"
                3 -> "媒体格式不受支持，请尝试其他线路"
                4 -> "当前解码器不支持此格式，请在设置里更换解码方式"
                6 -> "媒体需要有效的版权授权"
                else -> "播放中断，请重试或换源"
            } + " · " + error.errorCode
        }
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
            .setLoadControl(control).setTrackSelector(plan.selector(this, options)).setBandwidthMeter(meter)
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
            while (isActive) {
                delay(if (viewing.loopEnd > 0 && playing) 110 else 800)
                val now = SystemClock.elapsedRealtime()
                if (viewing.due(now)) {
                    player.pause()
                    explanation = "已到定时暂停时间"
                    continue
                }
                if (playing && !rollingWindow && player.isCurrentMediaItemSeekable) {
                    val intro = viewing.introSeek(player.duration)
                    if (intro > 0 && player.currentPosition < intro) { player.seekTo(intro); continue }
                    val restart = viewing.repeatAt(player.currentPosition,now)
                    if (restart != null) { player.seekTo(restart); continue }
                }
                if (buffering && player.playWhenReady && waitingSince != 0L && SystemClock.elapsedRealtime() - waitingSince >
                    (if (plan.weak) 55000L else 36000L) && recovery?.isActive != true) {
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
                if (player.currentPosition / 10000 != lastSaved / 10000) persist()
                if (viewing.reachedCredits(player.currentPosition,player.duration)) finishEpisode()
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
        if (media.live || media.audio || media.film.site == "bili" || media.cast != null ||
            media.cacheId.isNotBlank() || media.index + 1 !in media.currentLine.episodes.indices ||
            media.headers.isNotEmpty()) return
        val reserve = player.totalBufferedDuration
        val speed = player.playbackParameters.speed
        val complete = player.duration > 0 && player.duration - player.currentPosition <= reserve + 150L
        if (!complete && (adaptive.sequential || plan.weak && (reserve/speed < maxOf(22_000L,adaptive.targetMs) ||
            adaptive.targetBps < bitrate.coerceAtLeast(1_500_000)*2L))) {
            if (prefetch?.isActive == true) stopPrefetch()
            return
        }
        val bytes = PrefixBudget.bytes(player.duration,player.currentPosition,reserve,
            speed,bitrate,estimate,if (plan.weak) 1 else options.multiplier,now-lastDisruption)
        if (bytes <= 0 || boosting || viewing.loopEnd > 0 || viewing.remaining == 1 || !store.flag("next",true) ||
            store.flag("private") || !WarmCache.unmetered(this)) {
            if (prefetch?.isActive == true) stopPrefetch()
            return
        }
        if (prefetch?.isCompleted == false) return
        val next = media.selectEpisode(media.line, media.index + 1)
        if (!WarmCache.eligible(next) || next.episode.url == media.episode.url) return
        val key = selection
        prefetch = scope.launch {
            val result = try {
                WarmCache.preload(this@PlaybackService,next,options,bytes)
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
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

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

    private fun reopen(item: Playback, engine: String? = null) {
        val mark = if (item.live || rollingWindow) 0L else player.currentPosition.coerceAtLeast(if (prepared) 0L else item.start)
        val running = player.playWhenReady
        open(item.copy(start = mark),force = true,overrideEngine = engine,playNow = running)
    }

    /** Only an explicit quality in a verified live directory may be selected here.
     * Keep the current connection while the new FLV header is being checked. */
    internal fun changeLiveTier(item: Playback,tier: LiveTier,automatic: Boolean = false) {
        if (closing || current !== item || !item.live || tier !in item.liveTiers || !canRecoverSite()) return
        if (automatic) {
            if (!sourceAutomatic || streamSwitch?.isActive == true || !player.playWhenReady) return
        } else lockVideoTrack(item)
        if (tier.selected(item)) return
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
                explanation = "未能加载该画质，已保留当前直播"
                return@launch
            }
            reopen(ready,options.engine)
            sourceAutomatic = automatic
            explanation = (if (automatic) "自动画质 · " else "直播画质 · ") + tier.name
        }
        streamSwitch = pending
        pending.start()
    }

    /** The list belongs to the last resolved episode. Do not re-query or reopen a stale drawer. */
    internal fun changeStream(item: Playback, choice: StreamChoice, automatic: Boolean = false) {
        if (closing || current!==item || item.resolvedIndex!=item.index || choice !in item.streams ||
            item.cast!=null || item.live || item.cacheId.isNotBlank()) return
        if (item.stream == choice.url) { if (!automatic) lockVideoTrack(item); return }
        val bili = item.film.site == "bili"
        val site = CinemaData.catalog.find(item.film.site)
        if (!bili && (site == null || !CinemaData.catalog.authorized(site))) return
        if (!choice.url.web()) return
        val publicScope = item.publicOnly || site?.publicOnly == true
        val catalog = CinemaData.catalog
        val proxy = catalog.ownsPlaybackProxy(choice.url,item.film.site)
        if ((publicScope || bili) && !Net.isPublicEndpoint(choice.url) && !proxy) return
        if (!automatic) lockVideoTrack(item) else if (streamSwitch?.isActive == true || !sourceAutomatic) return
        val headers = item.streamHeaders[choice.url] ?: playbackScopedHeaders(item.stream,choice.url,item.headers)
        val updated = item.copy(stream=choice.url,headers=headers,publicOnly=publicScope,manifest=null)
        if (!proxy) {
            reopen(updated,options.engine)
            return
        }
        // Keep the old stream running until the new extensionless proxy has
        // identified its manifest. Capture the playhead at handover, not on tap.
        val epoch = selection
        val stamp = catalog.playbackRevision
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            val ready = try { withTimeoutOrNull(16_000) { catalog.prepareManifest(updated,requireAvailable=true) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ensureActive()
            if (closing || epoch != selection || current !== item || ended || nextLookup?.isActive == true ||
                stamp != catalog.playbackRevision || site == null || catalog.find(site.hash) !== site ||
                !catalog.authorized(site) || automatic && !sourceAutomatic) return@launch
            streamSwitch = null
            if (ready == null) {
                if (!automatic) explanation = "未能加载该画质，已保留当前画质"
                return@launch
            }
            reopen(ready,options.engine)
            if (automatic) explanation = "自动画质 · ${choice.name}"
        }
        streamSwitch = pending
        pending.start()
    }

    /** Switches the separated audio rendition at the current position without changing player engine. */
    internal fun changeAudioStream(item: Playback, choice: StreamChoice) {
        if (closing || current !== item || item.resolvedIndex != item.index || choice !in item.audioStreams ||
            item.audioStream == choice.url || item.cast != null || item.live || item.cacheId.isNotBlank()) return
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
        if (next == options.copy(rendering = next.rendering) && (native == null || options.surface == next.surface)) {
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

    fun applyOptions() {
        val item = current ?: return
        val next = PlaybackOptions.read(store)
        if (closing) return
        if (next == options.copy(decoder=next.decoder,rendering=next.rendering)) updateVideo(item,next)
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
        val position = if (item.live || rollingWindow) 0L else player.currentPosition.coerceAtLeast(item.start.takeIf { !prepared } ?: 0L)
        val sessionId = selection
        val nextEngine: String?
        val next: Playback
        val detail: String
        val wait: Long
        val status = generateSequence<Throwable>(error) { it.cause }.take(12).filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode
        if (generateSequence<Throwable>(error) { it.cause }.take(12).any { it is javax.net.ssl.SSLException || it is SecurityException } ||
            status in setOf(401,403,407,451) || reason == 6 || error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION) return false
        when {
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
             recovering: Boolean = false, playNow: Boolean = true) {
        if (closing || !force && current == item && player.mediaItemCount > 0) return
        videoOutput?.cancel()
        videoOutput = null
        clearPendingVideo()
        endBoost()
        persist()
        recovery?.cancel(); recovery = null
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
            recoverySite = if ((item.live && item.liveTiers.isEmpty()) || item.audio || item.cacheId.isNotEmpty() || item.cast != null) null
                else CinemaData.catalog.find(item.film.site)
            recoveryRevision = CinemaData.catalog.playbackRevision
            retriedOpen = false
            attemptedEngine = false
            recoveredDecoder = false
            omitEffects = false
            stalls = 0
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
        captions.stop()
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
        current = item
        startSampling(item,continuing && options.adaptive == oldAdaptive)
        PlaybackHealth.open(exo != null,item.live,item.audio,recovering,store.flag("private"))
        val cloud = CloudPlayback.isCloud(store, item)
        val accel = CloudSettings.read(store)
        val lowerPath = runCatching { URI(item.episode.url).path.orEmpty().lowercase() }.getOrDefault("")
        // Neither old signed URLs nor their outstanding reads belong to this selection.
        cloudProxy?.clearRoutes()
        val useCloudProxy = cloud && accel.enabled && item.episode.url.web() && !item.discImage &&
            item.manifestMime() == null && item.audioStream.isBlank() &&
            !item.live && item.cacheId.isBlank() && !lowerPath.endsWith(".m3u8") && !lowerPath.endsWith(".mpd")
        val playUri = if (useCloudProxy) {
            runCatching {
                getCloudProxy().register(
                    item.episode.url,
                    item.headers,
                    accel,
                    item.episode.name.ifBlank { item.film.name }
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
        val data = when {
            item.discImage -> DiscSource.forPlayback(this,item,options.agent)
            item.film.site == "ephemeral:magnet" -> MagnetStream.source(item.film.id)
            item.cacheId.isNotBlank() -> Offline.source(this,item.cacheId)
            useCloudProxy && playUri != item.episode.url -> getCloudProxy().dataSourceFactory()
            item.episode.url.web() -> {
                if (exo != null) manifestProbe = ManifestProbe.forItem(item)
                if (options.preload && !store.flag("private") && WarmCache.eligible(item))
                    WarmCache.source(this,item,options.agent,manifestProbe)
                else MediaNetwork.source(item,options.agent,probe=manifestProbe)
            }
            else -> DefaultDataSource.Factory(this)
        }
        // Wait for a known duration before seeking to an opening mark. An intro
        // longer than a short clip must not immediately end that clip.
        val mark = item.start.coerceAtLeast(0L)
        val speed = if (item.live || firstCast) 1f else (sessionSpeed ?: store.string("speed").toFloatOrNull() ?: 1f).coerceIn(.25f, 3f)
        when (val active = player) {
            is IjkEngine -> active.open(media,item,options,plan,data,mark)
            is ExoPlayer -> {
                val factory = DefaultMediaSourceFactory(data).setLoadErrorHandlingPolicy(StreamRetry(plan.weak))
                val source = runCatching {
                    if (item.audioStream.isNotBlank() && item.cacheId.isBlank() && !item.live) {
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
                    .setForceHighestSupportedBitrate(if (priorTracks != null && oldAdaptive == options.adaptive)
                        priorTracks.forceHighestSupportedBitrate else !options.adaptive && !sourceAutomatic)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT,
                        priorTracks?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true)
                    .apply { priorTracks?.overrides?.values?.forEach { addOverride(it) } }.build()
                when {
                    item.live || mark == 0L -> active.setMediaSource(source)
                    source is HlsMediaSource || source is DashMediaSource ->
                        active.setMediaSource(OnDemandResume(source,mark))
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
    fun canAdvance(delta: Int): Boolean {
        val item = current ?: return false
        if (item.live || item.cacheId.isNotEmpty() || closing) return false
        return item.queue?.let { it.songs.size > 1 && it.neighbor(item.film,delta) != null }
            ?: (item.index + delta in item.currentLine.episodes.indices)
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
        val target = item.index + delta
        if (target !in item.currentLine.episodes.indices) return false
        val next = item.selectEpisode(item.line, target)
        if (item.film.site == "bili" || item.film.site.length == 64) {
            if (nextLookup?.isActive == true) return true
            val sessionId = selection
            nextLookup = scope.launch {
                try {
                    var headers: Map<String, Map<String, String>> = emptyMap()
                    val prepared = if (item.film.site == "bili") {
                        BiliClient.resolve(store,next)
                    } else CinemaData.catalog.preparePlayback(next,recoverEmpty=options.routes=="auto") { headers = it }
                    val resolved = prepared.copy(streamHeaders = headers)
                    val stream = if (MagnetStream.isMagnet(resolved.episode.url)) {
                        MagnetStream.open(this@PlaybackService, resolved.episode.url, resolved.film.name, resolved.film.picture)
                    } else resolved
                    ensureActive()
                    if (selection == sessionId) { nextLookup = null; open(stream) }
                } catch (ex: Exception) {
                    if (ex !is CancellationException && selection == sessionId) failure = ex.forUser()
                }
            }
        } else open(next)
        return true
    }
    fun retry() = current?.let { open(it.copy(start = player.currentPosition.coerceAtLeast(0)), true) }
    fun persist() {
        if (owned == null || closing || !prepared || rollingWindow) return
        val item = current ?: return
        val pos = player.currentPosition.coerceAtLeast(0)
        if (pos == lastSaved || pos == 0L && !ended) return
        lastSaved = pos
        store.record(item, pos, player.duration)
        runCatching { CinemaWidgets.updateAll(this) }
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
        if (!player.playWhenReady || current?.audio != true && store.string("backgroundMode") != "audio") end()
    }
    override fun onDestroy() {
        stopSampling()
        PlaybackHealth.end()
        persist()
        releaseMagnet()
        cloudProxy?.stop()
        cloudProxy = null
        captions.stop()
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
