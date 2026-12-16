@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.app.PendingIntent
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
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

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
    private var waitingSince = 0L
    private var prefetch: Job? = null
    private var videoOutput: CompletableDeferred<Unit>? = null
    private var videoHosts = 0
    internal fun attachVideoHost(): () -> Unit {
        videoHosts++
        return {
            videoHosts--
            if (videoHosts == 0) videoOutput?.complete(Unit)
        }
    }
    private var recovery: Job? = null
    private var attempted = mutableSetOf<Int>()
    private var retriedOpen = false
    private var attemptedEngine = false
    private var recoveredDecoder = false
    private val health = DecoderHealth()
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
    private var retried = false
    private var closing = false
    private var selection = 0L
    private var nextLookup: Job? = null
    val viewing = ViewingPlan()
    private var preferredSpeed: Float? = null
    var boosting by mutableStateOf(false)
        private set
    fun beginBoost() {
        if (boosting || !playing || current?.live != false || closing) return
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
    private val listener = object : Player.Listener {
        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            if (width > 0 && height > 0) videoOutput?.complete(Unit)
        }
        override fun onTracksChanged(tracks: Tracks) { quality = tracks }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            health.reset()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            health.reset()
            if (!playWhenReady) endBoost()
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playing = isPlaying
            if (!isPlaying) persist()
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            val nextBuffering = playbackState == Player.STATE_BUFFERING
            if (nextBuffering && !buffering) {
                waitingSince = SystemClock.elapsedRealtime()
                if (prepared && player.playWhenReady) { stalls++; PlaybackHealth.buffering() }
            } else if (!nextBuffering) waitingSince = 0
            buffering = nextBuffering
            ended = playbackState == Player.STATE_ENDED
            if (playbackState == Player.STATE_READY) {
                prepared = true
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

    private fun buildExo(): ExoPlayer {
        // Never seed a slow link with the throughput of a preceding local transfer or a faster network.
        val meter = if (plan.fraction < .7f) DefaultBandwidthMeter.Builder(this)
            .setInitialBitrateEstimate(620_000L).setSlidingWindowMaxWeight(780)
            .setResetOnNetworkTypeChange(true).build() else DefaultBandwidthMeter.getSingletonInstance(this)
        bandwidth = meter
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildVideoRenderers(context: android.content.Context,extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,enableDecoderFallback: Boolean,eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,allowedVideoJoiningTimeMs: Long,
                out: ArrayList<androidx.media3.exoplayer.Renderer>) {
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
                    .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(androidx.media3.exoplayer.audio.TeeAudioProcessor(captions))).build()
        }.setEnableDecoderFallback(true)
        renderers.setMediaCodecSelector { mime, secure, tunnel ->
            val list = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunnel)
            when (options.decoder) {
                "soft" -> list.sortedByDescending { it.softwareOnly }
                "hardware" -> list.sortedByDescending { it.hardwareAccelerated }
                else -> list
            }
        }
        val created = ExoPlayer.Builder(this, renderers)
            .setLoadControl(plan.loadControl()).setTrackSelector(plan.selector(this, options)).setBandwidthMeter(meter)
            .setAudioAttributes(AudioAttributes.DEFAULT, !options.mix)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_LOCAL).build()
        created.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (owned === created && current != null) PlaybackHealth.dropped(droppedFrames)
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
                if (owned !== created) return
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
        scope.launch {
            while (isActive) {
                delay(if (viewing.loopEnd > 0 && playing) 110 else 800)
                val now = SystemClock.elapsedRealtime()
                if (viewing.due(now)) {
                    player.pause()
                    explanation = "已到定时暂停时间"
                    continue
                }
                if (playing && player.isCurrentMediaItemSeekable) {
                    val intro = viewing.introSeek(player.duration)
                    if (intro > 0 && player.currentPosition < intro) { player.seekTo(intro); continue }
                    val restart = viewing.repeatAt(player.currentPosition,now)
                    if (restart != null) { player.seekTo(restart); continue }
                }
                if (buffering && player.playWhenReady && waitingSince != 0L && SystemClock.elapsedRealtime() - waitingSince >
                    (if (options.weakNetwork) 55000L else 36000L) && recovery?.isActive != true) {
                    val media = current
                    if (media != null && media.episode.url.web()) {
                        waitingSince = 0
                        if (!attemptRecovery(media, PlaybackException("buffer timeout",null,PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))) {
                            failure = "连接超时，请重试或更换线路"
                            player.pause()
                        }
                    }
                }
                if (recoverSlowVideo() || !playing) continue
                if (prefetch == null && options.preload && !options.weakNetwork && player.duration > 0 &&
                    player.currentPosition >= player.duration * 4 / 5 && player.totalBufferedDuration >= minOf(8000L,player.duration-player.currentPosition-100)) {
                    val media = current
                    if (media != null && media.index + 1 < media.currentLine.episodes.size && !media.live && media.film.site != "bili" &&
                        media.headers.isEmpty() && options.routes != "manual") {
                        val next = media.selectEpisode(media.line, media.index + 1)
                        val key = selection
                        if (WarmCache.eligible(next)) prefetch = scope.launch {
                            try {
                                if (WarmCache.preload(this@PlaybackService,next,options) && key == selection) prefetched = true
                            } catch (ex: Exception) { if (ex is CancellationException) throw ex }
                        }
                    }
                }
                if (player.currentPosition / 10000 != lastSaved / 10000) persist()
                if (viewing.reachedCredits(player.currentPosition,player.duration)) finishEpisode()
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

    private fun recoverSlowVideo(): Boolean {
        val media = current
        val active = exo
        if (media == null || media.live || media.audio || active == null || !canUseSoftware() ||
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
        recoveredDecoder = true
        explanation = "画面持续卡顿，正在尝试 EXO 软解"
        open(media.copy(start = mark),true,"exo",recovering = true,playNow = active.playWhenReady)
        return true
    }

    private fun selectEngine(item: Playback, choice: String?) {
        val requested = PlaybackOptions.read(store)
        val desired = choice ?: requested.engine
        val path = runCatching { URI(item.episode.url).path.orEmpty().lowercase() }.getOrDefault("")
        val reason = when {
            desired != "ijk" -> ""
            item.cast != null -> "电脑投屏使用 EXO，仅接收已确认的媒体"
            item.cacheId.isNotBlank() -> "离线自适应分片使用 EXO"
            path.endsWith(".mpd") -> "DASH 多轨使用 EXO"
            item.publicOnly && path.endsWith(".m3u8") -> "公开目录的分片访问使用 EXO"
            path.endsWith(".m3u8") && (item.headers.keys.any { it.lowercase() !in listOf("user-agent","referer") } || !item.episode.url.web()) ->
                "受保护的 HLS 使用 EXO"
            else -> ""
        }
        val effective = requested.copy(engine = if (reason.isEmpty()) desired else "exo",
            decoder = if (recoveredDecoder && (desired == "exo" || reason.isNotEmpty())) "soft" else requested.decoder)
        if (reason.isNotEmpty()) explanation = reason
        val nextPlan = BufferPlan.choose(this, effective,item.live)
        if (options == effective && plan == nextPlan && (ijk != null) == (effective.engine == "ijk")) return
        val previous = player
        val level = previous.volume
        previous.removeListener(listener)
        previous.stop()
        options = effective
        plan = nextPlan
        val replacement = if (options.engine == "ijk") IjkEngine(this).also { bandwidth = null } else buildExo()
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
        val mark = if (item.live) 0L else player.currentPosition.coerceAtLeast(if (prepared) 0L else item.start)
        val running = player.playWhenReady
        open(item.copy(start = mark),force = true,overrideEngine = engine,playNow = running)
    }

    /** The list belongs to the last resolved episode. Do not re-query or reopen a stale drawer. */
    internal fun changeStream(item:Playback,choice:StreamChoice) {
        if (closing || current!==item || item.resolvedIndex!=item.index || choice !in item.streams ||
            item.stream==choice.url || item.cast!=null || item.live || item.cacheId.isNotBlank()) return
        val site=CinemaData.catalog.find(item.film.site) ?: return
        if (!CinemaData.catalog.authorized(site) || !choice.url.web() ||
            (item.publicOnly || site.publicOnly) && !Net.isPublicWeb(choice.url)) return
        reopen(item.copy(stream=choice.url,publicOnly=item.publicOnly || site.publicOnly),options.engine)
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
    private fun attemptRecovery(item: Playback, error: PlaybackException): Boolean {
        if (closing || options.routes == "manual" || recovery?.isActive == true || item.cacheId.isNotEmpty()) return false
        val reason = error.errorCode / 1000
        val position = if (item.live) 0L else player.currentPosition.coerceAtLeast(item.start.takeIf { !prepared } ?: 0L)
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
            options.routes == "auto" && item.film.site != "bili" && !item.film.site.startsWith("server:") -> {
                val match = item.film.lines.withIndex().firstNotNullOfOrNull { (index,line) ->
                    if (index in attempted) null else {
                        val ep = line.episodes.indices.singleOrNull { line.episodes[it].name == item.episode.name }
                        if (ep == null || (!line.episodes[ep].url.web() && !EpisodeAddress.needsLookup(
                                CinemaData.catalog.find(item.film.site),line.episodes[ep].url))) null
                        else item.selectEpisode(index, ep, position)
                    }
                } ?: return false
                next = match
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
                    val target = if (next.line != item.line) CinemaData.catalog.preparePlayback(next) else next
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
        prefetch?.cancel(); prefetch = null
        prefetched = false
        if (!recovering) {
            explanation = ""
            attempted.clear()
            retriedOpen = false
            attemptedEngine = false
            recoveredDecoder = false
            stalls = 0
        }
        attempted += item.line
        health.reset()
        checkedMime = ""
        softwareAlternative = ""
        val sessionSpeed = if (force && current?.historyKey == item.historyKey ||
            item.queue != null && item.queue.session == current?.queue?.session) player.playbackParameters.speed else null
        val firstCast = item.cast != null && item.film.identity != current?.film?.identity
        if (item.cast == null) restoreLocalLevel()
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
        lastSaved = -1
        failure = ""
        ended = false
        retried = false
        if (current?.film?.identity != item.film.identity) releaseMagnet()
        viewing.open(item,store,force)
        current = item
        PlaybackHealth.open(exo != null,item.live,item.audio,recovering,store.flag("private"))
        val media = MediaItem.Builder().setMediaId(item.historyKey).setUri(item.episode.url)
            .setStreamKeys(item.cachedTracks.map { androidx.media3.common.StreamKey(it.first,it.second,it.third) })
            .setMediaMetadata(MediaMetadata.Builder().setTitle(item.title).setArtist(item.film.actor.ifBlank { "流光影院" }).build()).build()
        val data = when {
            item.discImage -> DiscSource.forPlayback(this,item,options.agent)
            item.film.site == "ephemeral:magnet" -> MagnetStream.source(item.film.id)
            item.cacheId.isNotBlank() -> Offline.source(this,item.cacheId)
            options.preload && WarmCache.eligible(item) -> WarmCache.source(this,item,options.agent)
            item.episode.url.web() -> MediaNetwork.source(item,options.agent)
            else -> DefaultDataSource.Factory(this)
        }
        // Wait for a known duration before seeking to an opening mark. An intro
        // longer than a short clip must not immediately end that clip.
        val mark = item.start.coerceAtLeast(0L)
        val speed = if (item.live || firstCast) 1f else (sessionSpeed ?: store.string("speed").toFloatOrNull() ?: 1f).coerceIn(.25f, 3f)
        when (val active = player) {
            is IjkEngine -> active.open(media,item,options,plan,data,mark)
            is ExoPlayer -> {
                val source = runCatching {
                    DefaultMediaSourceFactory(data).setLoadErrorHandlingPolicy(StreamRetry(plan.fraction < .7f)).createMediaSource(media)
                }.getOrElse {
                    player.clearMediaItems()
                    failure = "无法打开该媒体，请尝试其他线路"
                    return
                }
                active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
                    .clearOverrides().setTrackTypeDisabled(C.TRACK_TYPE_TEXT,false).build()
                if (item.live) active.setMediaSource(source) else active.setMediaSource(source,mark)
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
                    val stream = if (item.film.site == "bili") BiliClient.resolve(store,next) else CinemaData.catalog.preparePlayback(next)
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
        if (owned == null || closing || !prepared) return
        val item = current ?: return
        val pos = player.currentPosition.coerceAtLeast(0)
        if (pos == lastSaved || pos == 0L && !ended) return
        lastSaved = pos
        store.record(item, pos, player.duration)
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
        releaseMagnet()
        prefetch?.cancel(); recovery?.cancel()
        endBoost()
        viewing.cancelTimer()
        viewing.resetLoop()
        current = null
        PlaybackHealth.end()
        player.stop()
        exo?.clearMediaItems()
        restoreLocalLevel()
        stopSelf()
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || current?.audio != true && store.string("backgroundMode") != "audio") end()
    }
    override fun onDestroy() {
        PlaybackHealth.end()
        persist()
        releaseMagnet()
        captions.stop()
        closing = true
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
