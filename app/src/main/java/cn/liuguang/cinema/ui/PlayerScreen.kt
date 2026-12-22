@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.core.net.toUri

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.*
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.*

private val tvShade = Brush.verticalGradient(
    0f to Color.Black.copy(.72f),.26f to Color.Black.copy(.06f),.42f to Color.Transparent,
    .68f to Color.Black.copy(.56f),1f to Color.Black.copy(.96f))
private val shading = Brush.verticalGradient(
    0f to Color.Black.copy(.9f), .31f to Color.Transparent, .57f to Color.Transparent,
    .80f to Color.Black.copy(.58f), 1f to Color.Black.copy(.94f)
)
internal val ratios = listOf("适应" to AspectRatioFrameLayout.RESIZE_MODE_FIT, "裁切" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
    "拉伸" to AspectRatioFrameLayout.RESIZE_MODE_FILL, "按宽度" to AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH)
internal enum class Drawer(val title: String) {
    Queue("播放队列"), More("更多播放选项"), Video("画面与解码"), Tools("播放工具"),
    Episodes("选集与线路"), Speed("播放速度"), Text("字幕与弹幕"), Match("匹配在线弹幕"),
    Info("媒体信息"), Tracks("清晰度与音轨"), Cast("投屏"), Schedule("定时与循环"),
    Timing("片头片尾"), Haptic("4D 震感"), Clip("导出片段"), Sources("切换片源"), External("选择外部播放器")
}

@Composable internal fun PlayerScreen(model: CinemaModel, activity: MainActivity, miniature: Boolean) {
    val service by PlaybackService.instance.collectAsState()
    val request = model.playback
    var problem by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    BackHandler(enabled=!miniature) { model.endVideo() }
    DisposableEffect(activity, attempt) {
        val token = SessionToken(activity, ComponentName(activity, PlaybackService::class.java))
        val future = MediaController.Builder(activity, token).buildAsync()
        var alive = true
        future.addListener({ if (alive && runCatching { future.get() }.isFailure) problem = true },
            androidx.core.content.ContextCompat.getMainExecutor(activity))
        onDispose { alive = false; MediaController.releaseFuture(future) }
    }
    DisposableEffect(service) {
        val detach = service?.attachVideoHost(activity.window.decorView.display)
        onDispose { detach?.invoke() }
    }
    LaunchedEffect(service, request) {
        if (request != null) service?.open(request)
    }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val ready = service
        val item = ready?.current
        when {
            problem -> Action("重新连接播放器", Icons.Outlined.Refresh, true) { problem = false; attempt++ }
            ready == null || item == null -> CircularProgressIndicator()
            else -> {
                LaunchedEffect(item) {
                    if (ready.current == item && (item.film.identity == model.playback?.film?.identity ||
                        item.queue != null && item.queue.session == model.playback?.queue?.session)) {
                        model.playback = item
                        model.detail?.takeIf { it.film.identity == item.film.identity }?.let {
                            model.detail = it.copy(line = item.line, index = item.index)
                        }
                    }
                }
                val pending = ready.pendingEpisode
                if (pending != null && !miniature && !activity.inPip && model.screen == Screen.Player &&
                    !model.preparingPlayback && model.viewingShare == null && model.spiderAction == null &&
                    model.playback == item && pending.owner === item) {
                    androidx.lifecycle.compose.LifecycleResumeEffect(ready,pending) {
                        if (ready.consumeEpisodePrompt(pending)) {
                            model.resumeEpisode(pending.next,pending.issue,pending.share) {
                                ready.currentEpisodePrompt(pending) && model.screen == Screen.Player && model.playback == item
                            }
                        }
                        onPauseOrDispose { }
                    }
                }
                PlayerContent(model, activity, ready, item, miniature)
            }
        }
    }
}

@Stable internal class Overlay(val model: CinemaModel, val engine: PlaybackService, val activity: MainActivity) {
    val player get() = engine.player
    val store get() = model.store
    var controls by mutableStateOf(true)
    var change by mutableIntStateOf(0)
    var locked by mutableStateOf(false)
    private var trail by mutableStateOf(emptyList<Drawer>())
    val drawerDepth get() = trail.size
    val parentDrawer get() = trail.lastOrNull()
    private var menu by mutableStateOf<Drawer?>(null)
    var menuReturn: Drawer? = null
    var drawer: Drawer?
        get() = menu
        set(value) {
            if (value == menu) return
            digits = ""
            controlPress = null
            if (value != null && remotePreview) preview = null
            val previous = menu
            menuReturn = null
            trail = when {
                value == null || previous == null -> emptyList()
                value in trail -> trail.takeWhile { it != value }.also { menuReturn = previous }
                previous == Drawer.More || previous == Drawer.Tools || value == Drawer.Match -> trail + previous
                else -> trail
            }
            menu = value
        }
    fun dismissDrawer() {
        if (menu != null) { drawer = null; touch() }
    }
    fun backInDrawer() {
        val prior = trail.lastOrNull()
        if (prior != null) drawer = prior else dismissDrawer()
    }
    var pos by mutableLongStateOf(0)
    var duration by mutableLongStateOf(0)
    var buffered by mutableLongStateOf(0)
    var tvTool = ""
    var focusedTvTool = ""
    private val tvTargets = mutableMapOf<String,FocusRequester>()
    fun tvTarget(tool: String) = tvTargets.getOrPut(tool) { FocusRequester() }
    fun tvSize() {
        expanded = !expanded
        tvTool = if (expanded) "" else "size"
        touch()
    }
    var railFocused by mutableStateOf(false)
    var playFocused by mutableStateOf(false)
    var digits by mutableStateOf("")
    var digitsChanged by mutableIntStateOf(0)
    var seeking by mutableStateOf<RemoteSeek?>(null)
    var controlPress: RemotePress? = null
    var remotePreview by mutableStateOf(false)
        private set
    private var mark by mutableStateOf<Long?>(null)
    var preview: Long?
        get() = mark
        set(value) {
            seeking = null
            controlPress = null
            remotePreview = false
            mark = value
        }
    fun previewRemote(value: Long?) {
        mark = value
        remotePreview = value != null
    }
    var hover by mutableStateOf<Long?>(null)
    var ratio by mutableIntStateOf(engine.options.ratio)
    private val subtitleLoads = CommentLoads()
    val subtitle get() = model.activeCaptions?.takeIf { it.key==engine.current?.captionKey }
    var sourceTracks by mutableStateOf<List<CaptionTrack>>(emptyList())
    var subtitleStatus by mutableStateOf("")
    var timing:SubtitleTiming
        get()=model.subtitleTiming
        set(value) { model.subtitleTiming=value }
    var draftTiming by mutableStateOf<SubtitleTiming?>(null)
    var manualSubtitle = false
    var draftStyle by mutableStateOf<SubtitleLook?>(null)
    fun clearExternal(user:Boolean = true) {
        subtitleLoads.invalidate()
        model.activeCaptions=null
        subtitleStatus=""
        timing=SubtitleTiming()
        draftTiming=null
        manualSubtitle=user
        if (user) {
            engine.captions.stop()
            showText=true
        }
    }
    suspend fun chooseTrack(item:Playback,track:CaptionTrack,automatic:Boolean=false) {
        if (item.captionKey!=engine.current?.captionKey || automatic && manualSubtitle) return
        load(item.historyKey,"字幕",automatic,origin=track.title) {
            CaptionSources.read(activity,store,item,track)
        }
    }
    val motor = MovieMotor(activity)
    var hapticScore by mutableStateOf<HapticScore?>(null)
    var hapticEpisode by mutableStateOf("")
    var hapticStrength by mutableFloatStateOf(.54f)
    var comments by mutableStateOf<List<TimedText.Cue>>(emptyList())
    var window by mutableStateOf<CommentWindow?>(null)
    var commentStatus by mutableStateOf("")
    private val loads = CommentLoads()
    var request by mutableStateOf<CommentRequest?>(null)
    var searchStatus by mutableStateOf("")
    var commentStyle by mutableStateOf(DanmakuStyle.read(store))
    var lastMatchedPref by mutableStateOf<CommentPreference?>(null)
    var manualComments by mutableStateOf(false)
    fun cancelMatch() { request=null; searchStatus="" }
    fun matchComments(automatic: Boolean = false, force: Boolean = false) {
        val key=engine.current?.historyKey ?: return
        val pref=CommentPreference.read(store)
        if (automatic && (loads.importing() || !showComments || manualComments)) return
        if (automatic && !force && (window!=null || comments.isNotEmpty() || request!=null)) return
        if (pref.source==CommentPreference.ORIGINAL) return
        if (!automatic) manualComments = false
        loads.invalidate()
        showComments=true
        searchStatus=""
        request=CommentRequest(key,automatic,pref)
    }
    fun clearComments() {
        cancelMatch()
        loads.invalidate()
        window = null
        comments = emptyList()
        commentStatus = ""
        lastMatchedPref = null
        manualComments = false
    }
    fun attach(api: CommentCatalog, match: CommentMatch) {
        clearComments()
        manualComments = true
        showComments = true
        commentStatus = "正在加载弹幕…"
        window = CommentWindow(api,match,"","")
    }
    var lyrics by mutableStateOf<List<TimedText.Cue>>(emptyList())
    var captionOffset by mutableLongStateOf(0)
    var commentsTab by mutableStateOf(false)
    fun captions(comments: Boolean = false) {
        commentsTab = comments
        drawer = Drawer.Text
    }
    var pictureHeight by mutableIntStateOf(0)
    private var visibleComments by mutableStateOf(store.flag("danmaku", true))
    var showComments: Boolean
        get() = visibleComments
        set(value) {
            if (!value) { cancelMatch(); loads.invalidate() }
            if (visibleComments != value) {
                visibleComments = value
                store.put("danmaku", value)
            }
        }
    var showText by mutableStateOf(true)
    var file by mutableStateOf("字幕")
    var muted by mutableStateOf(engine.player.volume == 0f)
    var audioLevel by mutableFloatStateOf(engine.player.volume.takeIf { it > 0f } ?: 1f)
    var gesture by mutableStateOf("")
    var expanded by mutableStateOf(false)
    fun mute() {
        muted = !muted
        player.volume = if (muted) 0f else audioLevel
        touch()
    }
    var speed by mutableFloatStateOf(1f)
    val step get() = (store.string("seek").toLongOrNull() ?: 5L).coerceIn(1, 180) * 1000
    fun touch() { controls = true; change++ }
    fun toggle() {
        if (engine.ended) { engine.seekFromUser(0); player.play() }
        else if (player.playWhenReady) player.pause() else player.play()
        touch()
    }
    fun seek(to: Long) {
        if (!engine.rangeRestricted && !engine.rollingWindow && duration > 0 && player.isCurrentMediaItemSeekable) {
            pos = to.coerceIn(0, duration)
            engine.viewing.userSeek(pos,duration)
            engine.seekFromUser(pos)
        }
        preview = null
        touch()
    }
    fun landscape() {
        expanded = true
        if (activity.canRotate) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        touch()
    }
    fun portrait() {
        if (!activity.canRotate && !expanded) { close(); return }
        expanded = false
        if (activity.canRotate) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        touch()
    }
    fun close() {
        when {
            digits.isNotEmpty() -> { digits = ""; touch() }
            drawer != null -> backInDrawer()
            preview != null -> { preview = null; touch() }
            locked -> { locked = false; touch() }
            expanded -> {
                tvSize()
                if (activity.canRotate) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            else -> {
                engine.persist()
                if (player.playWhenReady && !engine.ended && engine.failure.isEmpty() && model.minimizeVideo()) return
                if (engine.current?.cast != null) model.receiver.cancel()
                if (engine.current?.cast != null || engine.current?.audio != true && store.string("backgroundMode") != "audio") {
                    engine.end()
                    model.playback = null
                }
                model.playingVisible = false
                model.back()
            }
        }
    }
    suspend fun load(key: String, kind: String, automatic: Boolean = false,
                     origin: String? = null, read: suspend () -> String) {
        if (key!=engine.current?.historyKey) throw CancellationException()
        val dm=kind=="弹幕"
        if (automatic && dm && (!showComments || comments.isNotEmpty() || window!=null || request!=null)) return
        if (dm && !automatic) cancelMatch()
        val guard=when (kind) { "弹幕" -> loads; "字幕" -> subtitleLoads; else -> null }
        val captionKey=engine.current?.captionKey
        val ticket = if (guard!=null) guard.begin(automatic) ?: return else 0L
        if (kind=="字幕") subtitleStatus="正在读取字幕…"
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (key!=engine.current?.historyKey || guard?.valid(ticket,key,engine.current?.historyKey)==false ||
                kind=="字幕" && captionKey!=engine.current?.captionKey)
                throw CancellationException()
        }
        try {
            val session=if (automatic && dm && origin!=null) store.commentSession() else null
            val cacheKey=if (session!=null) "origin|$key|$origin" else ""
            val cached=session?.read(cacheKey)?.cues?.takeIf { it.isNotEmpty() }
            checkCurrent()
            val cues=if (cached!=null) cached else {
                val raw=read()
                checkCurrent()
                if (automatic && raw.isBlank()) return
                val parsed = withContext(Dispatchers.Default) {
                    if (dm) TimedText.comments(if (raw.trimStart().startsWith("<")) raw else RepositoryInput.normalizeJson(raw),"","")
                    else if (kind=="字幕") CaptionFiles.parse(raw) else TimedText.captions(raw)
                }
                checkCurrent()
                if (parsed.isEmpty()) throw UserProblem("没有找到可用的$kind，请核对格式")
                if (session!=null) session.write(cacheKey,CommentArchive.Record(parsed))
                checkCurrent()
                parsed
            }
            when (kind) {
                "弹幕" -> {
                    clearComments()
                    comments=cues
                    if (automatic) {
                        lastMatchedPref=CommentPreference.read(store)
                        commentStatus="来源自带 · ${cues.size} 条"
                    } else { manualComments=true; showComments=true }
                }
                "歌词" -> lyrics = cues
                "字幕" -> {
                    timing=SubtitleTiming()
                    draftTiming=null
                    manualSubtitle=!automatic
                    model.activeCaptions=LoadedCaptions(requireNotNull(captionKey),origin ?: "外部字幕",cues)
                    if (!automatic) { engine.captions.stop(); showText=true }
                }
            }
        } catch (ex: Exception) {
            checkCurrent()
            throw ex
        } finally {
            if (kind=="字幕" && guard?.valid(ticket,key,engine.current?.historyKey)==true) subtitleStatus=""
            guard?.finish(ticket)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PlayerContent(model: CinemaModel, activity: MainActivity, engine: PlaybackService, item: Playback, miniature: Boolean) {
    val player = engine.player
    val fonts = LocalFonts.current
    val state = remember(engine,activity) { Overlay(model, engine,activity) }
    val layout = LocalLayout.current
    val focus = remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }
    val failureFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val pip = activity.inPip || miniature
    // Keep a tablet's split and the original video surface. Only the controls
    // switch to remote navigation for this player, never the saved preference.
    val remoteWindow = !item.audio && layout.width >= 550.dp && layout.height >= 360.dp &&
        layout.width > layout.height && LocalFold.current == null
    var remoteInput by remember(layout.mode,remoteWindow) { mutableStateOf(false) }
    val tvControls = layout.tv || remoteInput
    val resizable = remoteWindow && layout.twoPanes
    val controlLayout = if (remoteInput) layout.copy(mode = LayoutMode.Tv) else layout
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(miniature) {
        if (miniature) {
            state.dismissDrawer()
            state.locked=false
            state.expanded=false
            state.cancelMatch()
        }
    }
    VideoFramePreference(activity,engine,!pip && !item.audio)
    val liveText by engine.captions.text.collectAsState()
    LaunchedEffect(item.broadcastSource, item.film.id) {
        if (item.live && item.broadcastSource.isNotBlank() && !model.store.flag("private"))
            model.store.put("live.last." + item.broadcastSource,item.film.id)
    }
    val connected by engine.captions.active.collectAsState()
    val locked = state.locked
    val revision by model.store.preferenceRevision.collectAsState()
    FollowHaptics(state,item.historyKey,!pip && !layout.tv && !item.audio && !item.live)
    LoadSubtitles(state,item)
    val subtitleLook=state.draftStyle ?: remember(revision) { SubtitleLook.read(model.store) }
    val dmStyle = remember(revision) { DanmakuStyle.read(model.store) }
    val dmPref = remember(revision) { CommentPreference.read(model.store) }
    val dmPrivate = remember(revision) { model.store.flag("private") }
    val dmFilter = remember(revision) { CommentRules.read(model.store) }
    val dmEnabled = remember(revision) { model.store.flag("danmaku",true) }
    LaunchedEffect(dmStyle, dmEnabled) {
        state.commentStyle=dmStyle
        if (state.showComments!=dmEnabled) state.showComments=dmEnabled
    }
    SmartComments(state,item,dmPref,dmPrivate)
    val flipToPause = remember(revision) { model.store.flag("faceDown") }
    PauseOnFaceDown(flipToPause && !layout.tv && !locked && !item.audio && !pip && engine.playing) {
        if (engine.current === item && player.isPlaying && !activity.inPip && !state.locked) {
            player.pause()
            state.touch()
            model.alert("屏幕朝下，已暂停播放")
        }
    }
    var pointer by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var importedFor by remember { mutableStateOf("") }
    val readFile = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        activity.returningFromFiles = false
        if (uri != null && importedFor == item.captionKey) scope.launch {
            val key = item.historyKey
            val kind = state.file
            try {
                if (kind == "震感轨道") {
                    val score = withContext(Dispatchers.IO) {
                        val bytes = activity.contentResolver.openInputStream(uri)?.use { it.bounded(HapticScore.MAX_BYTES) }
                            ?: throw UserProblem("无法读取震感文件")
                        HapticScore.read(String(bytes,Charsets.UTF_8))
                    }
                    if (key == engine.current?.historyKey) {
                        state.hapticScore = score
                        state.hapticEpisode = key
                        model.alert("已载入 ${score.cues.size} 段震感")
                    }
                } else {
                    state.load(key,kind) { MediaExtras.readText(activity,uri) }
                    model.alert("已载入$kind")
                }
            } catch (ex: Exception) { if (ex !is CancellationException) model.alert(ex.forUser()) }
        }
    }
    val launch: (String) -> Unit = { type ->
        state.file = type
        importedFor = item.captionKey
        activity.returningFromFiles = true
        state.drawer = null
        runCatching { readFile.launch(arrayOf("*/*")) }.onFailure {
            activity.returningFromFiles = false
            model.alert("设备没有提供文件选择器")
        }
    }
    BackHandler(enabled=!miniature) { state.close() }
    DisposableEffect(activity,miniature) {
        val orientation = activity.requestedOrientation
        val brightness = activity.window.attributes.screenBrightness
        onDispose {
            engine.endBoost()
            activity.window.attributes = activity.window.attributes.apply { screenBrightness = brightness }
            if (!miniature && activity.canRotate) activity.requestedOrientation = orientation
            activity.returningFromFiles = false
        }
    }
    DisposableEffect(locked,pip,activity.canRotate) {
        val orientation = activity.requestedOrientation
        val freeze = activity.canRotate && !layout.tv && locked && !pip
        if (freeze) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        onDispose { if (freeze && activity.canRotate && activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED)
            activity.requestedOrientation = orientation }
    }
    LaunchedEffect(item, pip, player, engine.playing) { activity.refreshPip() }
    LaunchedEffect(item, pip, player) {
        state.ratio = engine.options.ratio
        if (!pip && !tvControls) runCatching { focus.requestFocus() }
        state.pictureHeight = 0
        state.speed = player.playbackParameters.speed
        state.preview = null
        state.hover = null
        state.touch()
        while (isActive) {
            state.pos = player.currentPosition.coerceAtLeast(0)
            state.duration = if (engine.rollingWindow) 0L else player.duration.coerceAtLeast(0)
            state.buffered = player.bufferedPosition.coerceAtLeast(0)
            if (!item.audio && !pip) state.pictureHeight = player.videoSize.height
            delay(if (!pip && (state.controls || item.audio)) 160L else 800L)
        }
    }
    LaunchedEffect(engine.failure, tvControls, state.drawer, item.historyKey) {
        if (tvControls && engine.failure.isNotEmpty() && state.drawer == null) {
            withFrameNanos { }
            runCatching { failureFocus.requestFocus() }
        }
    }
    LaunchedEffect(item.historyKey,item.line,item.index) {
        state.motor.stop()
        state.hapticEpisode = ""
        state.hapticScore = null
        state.lyrics = emptyList()
        state.captionOffset = 0
        val fields = listOf(item.film.lyrics to "歌词")
        fields.forEach { (value, name) ->
            if (value.isNotBlank()) try {
                state.load(item.historyKey,name,automatic=true) {
                    when {
                        value.startsWith("content://") && item.film.site == "local" -> MediaExtras.readText(activity,value.toUri())
                        !value.web() -> value
                        else -> ""
                    }
                }
            } catch (ex: Exception) { if (ex is CancellationException) throw ex else model.alert("$name 读取失败，可手动导入") }
        }
    }
    LaunchedEffect(item.historyKey,item.line,item.index,item.danmaku) { state.clearComments() }
    LaunchedEffect(item.historyKey,item.line,item.index,item.danmaku,state.showComments,dmPref,dmPrivate,pip) {
        if (!state.showComments || pip || item.live || item.audio || state.manualComments) return@LaunchedEffect
        if (state.lastMatchedPref!=null && state.lastMatchedPref!=dmPref) state.clearComments()
        if (state.request!=null && state.request?.preferences!=dmPref) state.cancelMatch()
        val value = item.danmaku
        val preferOrigin = item.film.site=="bili" || item.biliAccess!=null || dmPref.source==CommentPreference.ORIGINAL ||
            dmPref.source==CommentPreference.AUTO || dmPrivate || !value.web()
        if (value.isNotBlank() && preferOrigin && state.comments.isEmpty() && state.window==null) {
            try {
                state.load(item.historyKey,"弹幕",automatic=true,origin=value.takeIf { it.web() }) {
                    when {
                        value.web() -> withContext(Dispatchers.IO) {
                            CommentPayload.decode(Net.read(value,limit=CommentPayload.LIMIT,
                                publicOnly=item.publicOnly || item.film.publicOnly || item.film.site=="bili").bytes)
                        }
                        value.startsWith("content://") && item.film.site=="local" -> MediaExtras.readText(activity,value.toUri())
                        !value.startsWith("content://") -> value
                        else -> ""
                    }
                }
            } catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { state.commentStatus="来源弹幕暂不可用，可手动匹配" }
        }
        val fromCatalog = model.catalog.entries.value.any { repo -> repo.sites.any { it.hash==item.film.site } }
        if (dmPref.source != CommentPreference.ORIGINAL && state.engine.current?.historyKey==item.historyKey &&
            CommentMatcher.maySend(item, dmPrivate, fromCatalog)) state.matchComments(automatic = true)
    }
    FollowComments(state,item)
    LaunchedEffect(engine.explanation, engine.buffering) {
        if (engine.explanation.isNotEmpty() && !engine.buffering) {
            delay(4400)
            engine.clearExplanation()
        }
    }
    LaunchedEffect(engine.ended) { if (engine.ended && !pip) state.touch() }
    LaunchedEffect(item, pip, layout.mode) {
        state.digits = ""
        state.preview = null
        state.tvTool = ""
        state.focusedTvTool = ""
    }
    LaunchedEffect(windowFocused,tvControls,state.seeking,item,player) {
        if (!windowFocused || !tvControls || pip) {
            state.controlPress = null
            if (state.remotePreview) state.preview = null
            return@LaunchedEffect
        }
        val press = state.seeking ?: return@LaunchedEffect
        while (state.seeking === press) {
            val wait = press.nextTick(android.os.SystemClock.uptimeMillis()) ?: break
            delay(wait)
            if (state.seeking !== press) return@LaunchedEffect
            if (engine.current !== item || engine.player !== player || state.drawer != null ||
                !player.isCurrentMediaItemSeekable || state.duration <= 0 || engine.rollingWindow) {
                state.preview = null
                return@LaunchedEffect
            }
            val at = press.mark(android.os.SystemClock.uptimeMillis(),state.duration)
            state.previewRemote(at)
            if (at == 0L || at == state.duration) break
        }
    }
    LaunchedEffect(state.digitsChanged) {
        if (state.digits.isNotEmpty()) {
            delay(4200)
            state.digits = ""
        }
    }
    val previewing by remember(state) { derivedStateOf { state.preview != null } }
    LaunchedEffect(state.change, state.drawer, previewing, pointer, engine.playing, state.controls,tvControls) {
        if (state.controls && state.drawer == null && !previewing && engine.playing && !pointer) {
            delay(if (tvControls) 5000L else 3000L)
            state.controls = false
        }
    }
    LaunchedEffect(item, pip, tvControls, state.drawer, state.controls, locked) {
        // Visible TV targets are requested inside TvPlayback after its animated
        // content enters composition. Requesting here can lose a just-opened bar.
        if (!pip && state.drawer == null && (!state.controls || tvControls && locked))
            runCatching { focus.requestFocus() }
    }
    val shortcuts = if (pip) Modifier else Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent {
        if (!tvControls && remoteWindow && !locked && state.drawer == null && it.playbackRemote()) {
            remoteInput = true
            if (it.key.isConfirm() || state.controls && (it.key == Key.DirectionLeft || it.key == Key.DirectionRight || it.key == Key.DirectionUp)) {
                state.tvTool = when {
                    it.key == Key.DirectionLeft -> Icons.Outlined.ClosedCaption.name
                    it.key == Key.DirectionRight && resizable -> "size"
                    it.key == Key.DirectionUp -> "rail"
                    else -> ""
                }
                state.touch()
                return@onPreviewKeyEvent true
            }
        }
        state.handleKey(it,item,layout.tv || remoteInput,focused,actionFocus,resizable)
    }.tvConfirm(tvControls && focused && !locked && state.drawer == null && !previewing && state.digits.isEmpty(),
        item, state::toggle) { state.quickOptions() }.focusable()
    val input = Modifier.movieGestures(state,activity,item)
    val hinge = LocalFold.current?.takeIf { !pip && !layout.tv }
    val twoPanes = !state.expanded && layout.twoPanes && layout.width >= layout.height
    val tabletSplit = hinge == null && !pip && twoPanes && !item.audio
    var side by remember { mutableFloatStateOf(model.store.string("tablet.side").toFloatOrNull()
        ?.takeIf { it.isFinite() }?.coerceIn(.24f,.49f) ?: .34f) }
    // A paused SurfaceView can lose the last decoded frame on a size change.
    // Use the same non-animated safe edges for measuring and placing the pane.
    val safeFrame = WindowInsets.safeDrawing.union(WindowInsets.waterfall).union(WindowInsets.statusBarsIgnoringVisibility)
    val division = if (pip || layout.tv || item.audio) null else hinge ?: when {
        twoPanes -> TabletPanel.divide(layout.width,side)
        !state.expanded && layout.height > layout.width * 1.09f && layout.height >= 476.dp -> {
            val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
            val h = with(LocalDensity.current) {
                val width = layout.width - (safeFrame.getLeft(this,direction) + safeFrame.getRight(this,direction)).toDp()
                (width.coerceAtLeast(0.dp) * 9f/16f + safeFrame.getTop(this).toDp()).coerceAtMost(layout.height * .57f)
            }
            Fold(false,h,h)
        }
        else -> null
    }
    val compact = division != null
    DisposableEffect(compact,miniature) {
        if (!miniature) model.splitPlayer = compact
        onDispose { model.splitPlayer = null }
    }
    if (item.audio && !pip && !layout.tv) {
        Box((Modifier.secondPane(hinge)).then(shortcuts)) {
            CompositionLocalProvider(LocalLayout provides (hinge?.area(layout) ?: layout)) {
                SoundStage(state,item,Modifier.fillMaxSize())
                PlayerDrawers(model,item,state,launch)
            }
        }
        return
    }
    var sideFirst by remember { mutableStateOf(model.store.flag("tablet.sideFirst")) }
    val flipped = tabletSplit && sideFirst
    val split = if (division != null) {
        val excludes = if (flipped) WindowInsetsSides.Start else if (division.vertical) WindowInsetsSides.End else WindowInsetsSides.Bottom
        Modifier.firstPane(division).background(ink).consumeWindowInsets(safeFrame.only(excludes)).windowInsetsPadding(safeFrame)
    } else Modifier.fillMaxSize()
    Box(Modifier.fillMaxSize().then(shortcuts).background(if (compact) palette.background else Color.Black)) {
        Box(Modifier.fillMaxSize()) {
            Box(split.align(if(flipped) Alignment.TopEnd else Alignment.TopStart).testTag("video-pane").background(Color.Black)) {
                if (item.audio) AudioBackdrop(item, state, pip)
                // Replacing an EXO graph for the same item must not tear down the
                // SurfaceView. Rebind only the player while the output kind is unchanged.
                else key(engine.ijk != null, engine.videoSurface, item.historyKey) { AndroidView(factory = { context ->
                    val view = if (engine.videoSurface) PlayerView(context) else
                        android.view.LayoutInflater.from(context).inflate(cn.liuguang.cinema.R.layout.player_texture, android.widget.FrameLayout(context), false) as PlayerView
                    view.apply {
                        // API 34 can otherwise crop SurfaceView independently of its Compose parent.
                        if (android.os.Build.VERSION.SDK_INT == 34 && videoSurfaceView is android.view.SurfaceView)
                            setEnableComposeSurfaceSyncWorkaround(true)
                        useController = false
                        // A view belongs to this episode only. Keep its last frame
                        // visible while a replacement source prepares the same scene.
                        setKeepContentOnPlayerReset(true)
                        isFocusable = false
                        descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        keepScreenOn = false
                        this.player = player
                        activity.bindVideo(videoSurfaceView)
                    }
                }, modifier = Modifier.fillMaxSize(), onRelease = { activity.unbindVideo(it.videoSurfaceView); it.player = null }, update = {
                    if (it.player !== player) it.player = player
                    it.resizeMode = ratios[state.ratio].second
                    it.subtitleView?.let { subtitles ->
                        subtitles.visibility = if (state.showText && state.subtitle==null && !connected && liveText.isBlank()) View.VISIBLE else View.GONE
                        subtitleLook.applyEmbedded(subtitles,compact,pip,tvControls && state.controls && !pip,fonts.face("subtitle"))
                    }
                }) }
                if (!pip && engine.failure.isEmpty() && state.showComments && state.comments.isNotEmpty()) AndroidView(factory = { DanmakuView(it,model::alert) },
                    modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout), onRelease = { it.release() }, update = {
                        it.configure(player,state.comments,fonts.face("danmaku"),dmStyle,model.textScale,dmFilter)
                    })
                if (state.showText) SubtitleLayer(state,subtitleLook,pip,compact,liveText,connected)
                // A tiny seek or rendition switch shouldn't flash an indeterminate
                // indicator over the picture. Animate controls, never the video surface.
                var waiting by remember(player,item) { mutableStateOf(false) }
                LaunchedEffect(engine.buffering,item,player,pip) {
                    if (engine.buffering && !item.audio && !pip) {
                        delay(235)
                        waiting = true
                    } else waiting = false
                }
                androidx.compose.animation.AnimatedVisibility(waiting,Modifier.align(Alignment.Center),
                    enter=if (layout.reduce) EnterTransition.None else fadeIn(tween(120)) + scaleIn(tween(180,easing=glide),initialScale=.9f),
                    exit=if (layout.reduce) ExitTransition.None else fadeOut(tween(96))) {
                    CircularProgressIndicator(color=Color.White)
                }
                QualityNotice(engine.feedback,state.controls,pip || state.drawer != null)
                if (!pip && engine.explanation.isNotBlank() && (engine.buffering || state.controls)) {
                    Text(engine.explanation, Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(top = if(compact) 42.dp else 74.dp).glass(radius,Optic.Cinema).padding(horizontal = 14.dp,vertical = 8.dp),
                        style = typography.labelMedium, color = Color.White)
                }
                if (!pip) {
                    Box(Modifier.matchParentSize().then(input))
                    if (connected) Text("实时转写中", Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = if (state.controls) 78.dp else 22.dp)
                        .clip(radius).background(Color.Black.copy(.7f)).clickable { engine.captions.stop() }.padding(9.dp), color = Color.White, style = typography.labelMedium)
                    CompositionLocalProvider(LocalContentColor provides Color.White, LocalCinema provides true) {
                        val chrome = remember {
                            androidx.compose.animation.core.MutableTransitionState(tvControls || layout.reduce)
                        }.apply { targetState = state.controls && state.drawer == null }
                        androidx.compose.animation.AnimatedVisibility(chrome,
                            enter = when {
                                layout.reduce -> EnterTransition.None
                                tvControls -> fadeIn(tween(110))
                                else -> fadeIn(tween(98,easing=panelEase)) + slideInVertically(tween(170,easing=panelEase)) { it/45 }
                            },
                            exit = if (layout.reduce || tvControls && state.drawer!=null) ExitTransition.None
                                else fadeOut(tween(98))) {
                            val safeTv = if (compact) 12.dp else controlLayout.safeTv.coerceAtLeast(12.dp)
                            Box(Modifier.fillMaxSize().background(if(tvControls) tvShade else shading).then(if(compact) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.systemGestures)))
                                .padding(horizontal = if (tvControls) safeTv else if (layout.small) 6.dp else 10.dp, vertical = if (tvControls) safeTv * .5f else 6.dp)) {
                                if (locked) {
                                    Box(Modifier.align(Alignment.CenterStart)) { Tool(Icons.Outlined.Lock, "解锁") { state.locked = false; state.touch() } }
                                } else if (tvControls) {
                                    CompositionLocalProvider(LocalLayout provides controlLayout) {
                                        TvPlayback(state,item,actionFocus,resizable)
                                    }
                                } else if (compact) {
                                    CompactControls(state,item,activity,actionFocus)
                                } else if (!layout.tv && !item.audio) {
                                    FilmControls(state,item,actionFocus)
                                } else {
                                    PlayerControls(state, item, activity, actionFocus) { pointer = it }
                                }
                                if (!locked) {
                                    Box(Modifier.align(Alignment.TopEnd).padding(top = 62.dp, end = 6.dp)) {
                                        Tool(Icons.Outlined.Share, "分享") { model.sharePlayback(item) }
                                    }
                                }
                            }
                        }
                        (state.preview ?: state.hover)?.let { mark ->
                            Preview(item, mark, model.store.flag("netPreview"), Modifier.align(Alignment.Center),
                                engine.hlsTimeline?.toOriginal(mark) ?: mark)
                        }
                    }
                    if (engine.failure.isNotEmpty() && state.drawer == null) {
                        Panel(Modifier.align(Alignment.Center).padding(18.dp).widthIn(max = 440.dp)) {
                            Text(engine.failure, color = palette.onSurface)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val blocked = engine.biliBlocked
                                if (blocked == null) Action("重试", Icons.Outlined.Refresh, true,
                                    modifier = Modifier.focusRequester(failureFocus)) { engine.retry() }
                                else {
                                    val canLogin = model.catalog.biliOrigin(model.store,blocked.film) && model.store.string("bili.session").isEmpty()
                                    Action(if (canLogin) "登录后播放" else "重试所选集",Icons.Outlined.Refresh,true,
                                        modifier = Modifier.focusRequester(failureFocus)) {
                                        fun active() = model.screen == Screen.Player && engine.current === item && engine.biliBlocked === blocked
                                        fun retry() { if (active()) model.requestPlay(blocked,accept=::active) }
                                        if (canLogin) model.askBiliLogin(valid=::active,complete=::retry) else retry()
                                    }
                                }
                                if (BiliClient.refreshable(item)) Action(
                                    if (engine.biliRefreshing) "正在刷新 B 站地址…" else "刷新 B 站地址",
                                    Icons.Outlined.Refresh, enabled = !engine.biliRefreshing
                                ) { engine.refreshBili(item) }
                                if (ExternalPlayback.allowed(item)) Action("外部播放", Icons.AutoMirrored.Outlined.OpenInNew) {
                                    state.drawer = Drawer.External
                                }
                                if (item.film.lines.size > 1) Action("切换线路") { state.drawer = Drawer.Episodes }
                                if (state.canSwitch(item)) Action("换源") { state.drawer = Drawer.Sources }
                                Action("返回") { state.close() }
                                Action("分享", Icons.Outlined.Share) { model.sharePlayback(item) }
                            }
                        }
                    }
                    GestureFeedback(state)
                    if (tvControls && state.digits.isNotEmpty()) TvNumberPreview(state,item)
                }
            }
            if (division != null) {
                val skip = if (flipped) WindowInsetsSides.End else if (division.vertical) WindowInsetsSides.Start else WindowInsetsSides.Top
                val pane = if (flipped) Modifier.width(layout.width-division.end).fillMaxHeight()
                    else Modifier.secondPane(division)
                CompositionLocalProvider(LocalLayout provides division.area(layout)) {
                    NowPlaying(state,item,pane.testTag("playback-pane").background(ink)
                        .consumeWindowInsets(WindowInsets.safeDrawing.only(skip))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                        .background(LocalCanvas.current).safeDrawingPadding(),swap = if(tabletSplit) ({
                            sideFirst=!sideFirst
                            model.store.put("tablet.sideFirst",sideFirst)
                        }) else null)
                }
                if (tabletSplit && !locked && state.drawer == null) TabletGrip(division.start,layout.width,flipped,
                    replace = { side = it },persist = { model.store.put("tablet.side",side) })
            }
        }
        if (!pip) {
            Box(Modifier.secondPane(hinge)) {
                CompositionLocalProvider(LocalLayout provides (hinge?.area(controlLayout) ?: controlLayout)) {
                    PlayerDrawers(model,item,state,launch)
                }
            }
        }
    }
}
