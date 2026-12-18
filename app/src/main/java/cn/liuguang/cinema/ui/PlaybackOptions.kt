@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*

@Composable internal fun PlayerDrawers(model: CinemaModel, item: Playback, state: Overlay, launch: (String) -> Unit) {
    val layout = LocalLayout.current
    val wide = layout.width >= 600.dp
    val menu = state.drawer
    var last by remember { mutableStateOf<Drawer?>(null) }
    SideEffect { if (menu != null) last = menu }
    val enterMs = when { layout.reduce -> 0; layout.tv -> 128; else -> 250 }
    val exitMs = when { layout.reduce -> 0; layout.tv -> 104; else -> 155 }
    val shift = with(LocalDensity.current) { 18.dp.roundToPx() }
    // Keep the remote target legible on the first frame. Avoid compositing a
    // full-screen alpha layer over the decoder surface on large displays.
    AnimatedVisibility(menu != null,
        enter = if (layout.tv) EnterTransition.None else fadeIn(tween(enterMs,easing = glide)),
        exit = if (layout.tv) ExitTransition.None else fadeOut(tween(exitMs))) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(.42f)),
            contentAlignment = if (wide) Alignment.CenterEnd else Alignment.BottomCenter) {
            Box(Modifier.matchParentSize().focusProperties { canFocus = false }.clickable(indication = null, interactionSource = null,
                onClickLabel = "关闭面板", onClick = state::dismissDrawer))
            val font = LocalDensity.current.fontScale
            // Give the three segmented video settings room to stay side by side
            // even on 720p TVs with enlarged text. Keep the left picture visible.
            val tvWidth = (layout.width * .45f).coerceIn(406.dp,544.dp)
                .coerceAtLeast(76.dp + 285.dp * font).coerceAtMost(layout.width * .62f)
            val panel = if (wide) Modifier.width(if (layout.tv) tvWidth else 400.dp).fillMaxHeight()
                        else Modifier.fillMaxWidth().heightIn(max = layout.height * .87f)
            val corners = if (wide) RoundedCornerShape(topStart = 26.dp,bottomStart = 26.dp)
                          else RoundedCornerShape(topStart = 26.dp,topEnd = 26.dp)
            val progress = remember { mutableFloatStateOf(0f) }
            val rebound = remember { Animatable(0f) }
            var settling by remember { mutableStateOf(false) }
            LaunchedEffect(menu,wide) {
                if (menu != null) { rebound.stop(); settling=false; progress.floatValue=0f }
            }
            val threshold = with(LocalDensity.current) { 54.dp.toPx() }
            val visible = menu ?: last
            val offset = if (wide) Orientation.Horizontal else Orientation.Vertical
            val drag = rememberDraggableState { movement ->
                progress.floatValue = (progress.floatValue+movement).coerceIn(0f,threshold*3f)
            }
            if (visible != null) Surface(panel.animateEnterExit(
                enter = slideIn(tween(enterMs,easing = glide)) { if (layout.tv) androidx.compose.ui.unit.IntOffset(shift,0) else if (wide) androidx.compose.ui.unit.IntOffset(it.width/2,0) else androidx.compose.ui.unit.IntOffset(0,it.height/3) },
                exit = if (layout.tv) ExitTransition.None else slideOut(tween(exitMs)) { if (wide) androidx.compose.ui.unit.IntOffset(it.width/2,0) else androidx.compose.ui.unit.IntOffset(0,it.height/3) }
            ).graphicsLayer {
                val distance = if (settling) rebound.value else progress.floatValue
                translationX = if (wide) distance else 0f
                translationY = if (wide) 0f else distance
            }.clip(corners).glass(corners,Optic.Standard,palette.surface.copy(.96f)),shape = corners,color = Color.Transparent,contentColor = palette.onSurface) {
                val boundary = if (layout.tv) Modifier.focusProperties { onExit = { if (state.drawer!=null) cancelFocusChange() } }
                    .focusGroup().padding(vertical=(layout.safeTv*.48f).coerceAtMost(24.dp)) else Modifier
                Column(Modifier.then(boundary).windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal = if (layout.tv) 24.dp else 6.dp)) {
                    val handle = Modifier.draggable(drag,offset,enabled = !layout.tv,onDragStarted = {
                        if (settling) {
                            progress.floatValue = rebound.value
                            settling = false
                            rebound.stop()
                        }
                    },onDragStopped = { velocity ->
                        if (progress.floatValue >= threshold || velocity > threshold*14) {
                            // Preserve the drag offset for the exit, including at high velocity.
                            state.dismissDrawer()
                        } else if (layout.reduce) progress.floatValue = 0f
                        else if (progress.floatValue > 0) {
                            rebound.snapTo(progress.floatValue)
                            settling = true
                            rebound.animateTo(0f,spring(dampingRatio=.91f,stiffness=430f),
                                initialVelocity=velocity.coerceIn(-threshold*6,threshold*6))
                            progress.floatValue = 0f
                            settling = false
                        }
                    })
                    Column(handle, horizontalAlignment = Alignment.CenterHorizontally) {
                        if (!wide) Box(Modifier.padding(top = 9.dp,bottom = 4.dp).size(36.dp,4.dp)
                            .background(palette.onSurfaceVariant.copy(.36f),glassPill))
                        Row(Modifier.fillMaxWidth().padding(start = if (state.fromMore || visible == Drawer.Match) 0.dp else 14.dp,end = 2.dp)
                            .heightIn(min = 56.dp),verticalAlignment = Alignment.CenterVertically) {
                            if (state.fromMore || visible == Drawer.Match) Tool(Icons.AutoMirrored.Outlined.ArrowBack,
                                if (visible == Drawer.Match) "返回弹幕" else "返回更多选项",state::backInDrawer)
                            Text(when {
                                visible == Drawer.More && layout.tv -> "播放菜单"
                                visible == Drawer.Episodes && item.live -> "频道与线路"
                                visible == Drawer.Text && item.audio -> "歌词"
                                else -> visible.title
                            }, Modifier.weight(1f),
                                style = typography.titleLarge,fontWeight = FontWeight.Bold,maxLines = 1,overflow = TextOverflow.Ellipsis)
                            Tool(Icons.Outlined.Close,"关闭面板",state::dismissDrawer)
                        }
                    }
                    if (layout.tv) key(visible) { PlaybackOptions(model,item,state,visible,launch) }
                    else AnimatedContent(visible, transitionSpec = {
                        val direction = if (targetState==Drawer.More || initialState==Drawer.Match) -1 else 1
                        val ms = if (layout.reduce) 0 else 215
                        (fadeIn(tween(ms*3/4,ms/5)) + slideInHorizontally(tween(ms,easing=glide)) { direction*it/9 }) togetherWith
                            (fadeOut(tween(ms/2)) + slideOutHorizontally(tween(ms,easing=glide)) { -direction*it/14 }) using
                            SizeTransform(clip = true) { _,_ -> tween(ms,easing = glide) }
                    }, label = "播放面板切换") { page -> PlaybackOptions(model,item,state,page,launch) }
                }
            }
        }
    }
}

@Composable private fun SpeedGrid(value: Float, choose: (Float) -> Unit) {
    val focus = remember { FocusRequester() }
    val tv = LocalLayout.current.tv
    val normal = if (value in listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)) value else 1f
    LaunchedEffect(tv) { if (tv) focus.requestFocus() }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f).chunked(3).forEach { group ->
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                group.forEach { speed ->
                    val active = value == speed
                    val base = if (active) palette.primary else palette.surfaceVariant.copy(.46f)
                    Box(Modifier.weight(1f).then(if (normal==speed) Modifier.focusRequester(focus) else Modifier).heightIn(min = 54.dp).focusRing(controlRadius)
                        .clip(controlRadius).glass(controlRadius,Optic.Control,base)
                        .selectable(selected = active,role = Role.RadioButton) { choose(speed) },
                        contentAlignment = Alignment.Center) {
                        Text(if (speed == 1f) "原速" else "$speed×",style = typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,color = if (active) palette.onPrimary else palette.onSurface)
                    }
                }
            }
        }
    }
}

@Composable private fun PlaybackOptions(model: CinemaModel, item: Playback, state: Overlay, menu: Drawer,
                                        launch: (String) -> Unit) {
    val context = LocalContext.current
    val layout = LocalLayout.current
    val player = state.player
    val service = state.engine
    val scope = rememberCoroutineScope()
    val narrow = layout.width < 300.dp || LocalFold.current != null
    val focus = remember(menu) { FocusRequester() }
    var loading by remember(item) { mutableStateOf(false) }
    val connected by service.captions.active.collectAsState()
    var liveConsent by remember(item) { mutableStateOf(false) }
    var line by remember(item, menu) { mutableIntStateOf(item.line) }
    val messages = !item.audio && menu == Drawer.Text && state.commentsTab
    var term by remember(item, menu, messages) { mutableStateOf("") }
    fun read(kind: String, task: suspend () -> String) {
        if (loading) return
        val key = item.historyKey
        loading = true
        scope.launch {
            try {
                state.load(key,kind,read=task)
                model.alert("已载入$kind")
                if (state.drawer==menu) state.dismissDrawer()
            } catch (ex: Exception) { if (ex !is CancellationException) model.alert(ex.forUser()) }
            finally { loading = false }
        }
    }
    if (liveConsent) Confirm("开启本集实时字幕？", "只向百炼发送本集播放音轨。按所选区域计费，开启实时翻译还会提交识别文本。切集或点击转写标记即停止。", "开始转写", { liveConsent = false }) {
        liveConsent = false
        model.work { service.captions.start(SpeechConfig.from(model.store)); state.showText = true; state.dismissDrawer() }
    }
    if (menu == Drawer.Match) { MatchComments(state,item); return }
    if (layout.tv && menu == Drawer.Episodes) { TvEpisodeChoices(state,item); return }
    LaunchedEffect(menu) {
        if (layout.tv && menu != Drawer.More && menu != Drawer.Speed && state.drawer == menu)
            runCatching { focus.requestFocus() }
    }
    LazyColumn(Modifier.fillMaxWidth().testTag("playback-options").focusRequester(focus), contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (menu) {
            Drawer.Match -> Unit
            Drawer.Queue -> {
                val queue = item.queue
                if (queue != null) {
                    item {
                        Tags(QueueOrder.entries.map { it.title },queue.order.ordinal) {
                            service.order(QueueOrder.entries[it])
                        }
                    }
                    itemsIndexed(queue.songs,key = { _,song -> song.identity }) { index,song ->
                        val selected = song.id == item.film.id
                        Entry(song.name,if (selected) "正在播放" else "第 ${index+1} 首",
                            if (selected) Icons.Outlined.GraphicEq else Icons.Outlined.MusicNote) {
                            if (!selected) service.playTrack(index)
                            state.dismissDrawer()
                        }
                    }
                }
            }
            Drawer.Sources -> item { PlayerSources(state,item) }
            Drawer.External -> item { ExternalPlayers(state,item) }
            Drawer.Schedule -> item { ScheduleControls(state,item) }
            Drawer.Timing -> item { TimingControls(state,item) }
            Drawer.Clip -> item { key(item.historyKey) { ClipEditor(state,item) } }
            Drawer.Haptic -> item {
                Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(14.dp)) { HapticOptions(state,launch) }
            }
            Drawer.More -> {
                if (layout.tv) item { TvQuickChoices(state,item) }
                item { PlaybackSwitches(model,state,item) }
                if (!item.audio) item { PictureSwitches(model,state,item) }
                if (ExternalPlayback.allowed(item)) item {
                    Entry("外部播放器",if (item.episode.url.startsWith("content://")) "用其他应用打开此文件"
                        else "用其他应用打开此媒体", Icons.AutoMirrored.Outlined.OpenInNew) {
                        state.drawer = Drawer.External
                    }
                }
                if (!layout.tv && !item.live) item { Entry("播放速度", "${state.speed}×", Icons.Outlined.Speed) { state.drawer = Drawer.Speed } }
                if (!layout.tv) item { Entry("定时与循环",service.viewing.sleepLabel,Icons.Outlined.Bedtime) { state.drawer = Drawer.Schedule } }
                if (!item.live && !item.audio) item {
                    Entry("片头片尾",if (service.viewing.timing.own) "本片专属" else "跟随全局",Icons.Outlined.Timelapse) { state.drawer = Drawer.Timing }
                }
                if (!layout.tv) item { Entry(if (item.audio) "歌词" else "字幕与弹幕", if (item.audio) "导入、匹配与延迟" else "导入、匹配、延迟与屏蔽", Icons.Outlined.ClosedCaption) { state.captions() } }
                if (!layout.tv) item { Entry(if (item.audio) "音轨" else "清晰度与音轨", if (item.audio) "选择可用音轨" else "视频、音频与内嵌字幕", Icons.Outlined.Tune) { state.drawer = Drawer.Tracks } }
                if (item.film.site == "local" && !item.audio && !item.live && !item.discImage && item.episode.url.startsWith("content://")) item {
                    Entry("导出片段","从当前位置截取 5 至 15 秒",Icons.Outlined.ContentCut) {
                        player.pause()
                        state.drawer = Drawer.Clip
                    }
                }
                if (!item.audio && !item.live && !layout.tv && state.motor.available) item {
                    Entry("4D 震感",state.hapticScore?.let { "已载入 ${it.cues.size} 段" } ?: "导入 HE 1.0 轨道",Icons.Outlined.Vibration) {
                        state.drawer = Drawer.Haptic
                    }
                }
                if (!layout.tv && state.canSwitch(item)) item {
                    Entry("换源",model.catalog.find(item.film.site)?.name.orEmpty(),Icons.Outlined.SwapHoriz) { state.drawer = Drawer.Sources }
                }
                if (!layout.tv && item.hasChoices)
                    item { Entry(if(item.live) "频道与线路" else "选集与线路", item.episode.name, Icons.AutoMirrored.Outlined.PlaylistPlay) { state.drawer = Drawer.Episodes } }
                if (!item.audio) item {
                    Section("画面比例")
                    Tags(ratios.map { it.first }, state.ratio) { state.ratio = it }
                }
                if (!layout.tv && !item.audio) item {
                    Entry("锁定画面", "点锁形按钮或返回解锁", Icons.Outlined.Lock) { state.locked = true; state.dismissDrawer() }
                }
                if (!layout.tv && !item.audio && narrow) {
                    item { Entry("画中画","在悬浮小窗中播放",Icons.Outlined.PictureInPictureAlt) { state.dismissDrawer(); state.activity.pip() } }
                    item { Entry("投屏","选择播放设备",Icons.Outlined.Cast) { state.dismissDrawer(); model.go(Screen.Cast) } }
                }
                item { Entry("媒体信息", item.currentLine.name, Icons.Outlined.Info) { state.drawer = Drawer.Info } }
                if (item.episode.url.web() && item.cacheId.isEmpty() && !item.live && !item.film.site.startsWith("ephemeral:")) item {
                    Entry("下载本集", "离线文件保存在本机", Icons.Outlined.Download) {
                        model.work { Offline.add(context,item,model.store.string("downloadHeight").toIntOrNull() ?: 0); model.alert("已加入下载管理") }
                        state.dismissDrawer()
                    }
                }
                if (!layout.tv && !item.audio) item {
                    Entry("竖屏全屏","保持竖屏，隐藏下方选集区",Icons.Outlined.StayCurrentPortrait) {
                        state.dismissDrawer()
                        state.expanded = true
                        state.activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    }
                }
                item { Entry("打开媒体或磁力链接", "播放其他内容", Icons.Outlined.AddLink) { state.dismissDrawer(); model.promptStream = true } }
                if (item.cast != null) item {
                    Entry("断开电脑投屏", "将播放交还电脑", Icons.Outlined.CastConnected) {
                        state.dismissDrawer()
                        model.receiver.cancel()
                    }
                } else item { Entry("投屏", "选择目标设备", Icons.Outlined.Cast) { state.dismissDrawer(); model.go(Screen.Cast) } }
                item { Entry("播放设置", "解码、渲染与后台播放", Icons.Outlined.Settings) { state.dismissDrawer(); model.go(Screen.PlayerSettings) } }
            }
            Drawer.Episodes -> {
                if (!item.audio) item { VideoChoices(state,item) }
                else if (item.film.lines.size > 1) item {
                    Tags(item.film.lines.map { it.name }, line) { line = it }
                }
                if (item.live && item.stations.size > 1) {
                    item {
                        if (item.stations.size > 8) Field("搜索频道或分组",term,limit = 80) { term = it }
                    }
                    items(item.stations.withIndex().filter { it.value.name.contains(term,true) || it.value.group.contains(term,true) },
                        key = { "station-" + it.index }) { (i, station) ->
                        Entry(station.name, station.group, if (i == item.stationIndex) Icons.Outlined.GraphicEq else Icons.Outlined.LiveTv) {
                            if (i != item.stationIndex) model.play(LiveCodec.tune(item,i))
                            state.dismissDrawer()
                        }
                    }
                } else if (item.audio) {
                val episodes = item.film.lines[line].episodes
                if (episodes.size > 16) item {
                    OutlinedTextField(term, { term = it }, Modifier.fillMaxWidth(), label = { Text("搜索集名或编号") }, singleLine = true)
                }
                items(episodes.withIndex().filter { term.isEmpty() || it.value.name.contains(term, true) || (it.index+1).toString() == term }) { (i, episode) ->
                    val selected = line == item.line && i == item.index
                    Entry(episode.name, if (selected) "正在播放" else "",
                        if (selected) Icons.Outlined.GraphicEq else Icons.Outlined.PlayArrow) {
                        if (!selected) {
                            val same = episode.name == item.episode.name && !item.live
                            val mark = if (same) state.pos else model.store.resume(item.film, episode.name).let { if (it.finished || !model.store.flag("resume",true)) 0L else it.position }
                            model.play(item.selectEpisode(line, i, mark))
                        }
                        state.dismissDrawer()
                    }
                }
                }
            }
            Drawer.Speed -> {
                item { SpeedGrid(state.speed) { speed ->
                    player.setPlaybackSpeed(speed)
                    state.speed = speed
                    model.store.put("speed", speed)
                    state.dismissDrawer()
                } }
            }
            Drawer.Text -> {
                if (!item.audio) item {
                    Tags(listOf("字幕", "弹幕"),if (messages) 1 else 0) {
                        if (!loading) state.commentsTab = it == 1
                    }
                }
                if (!messages) item {
                    Toggle(if (item.audio) "显示歌词" else "显示字幕", "", state.showText) { state.showText = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val type = if (item.audio) "歌词" else "字幕"
                        Action("导入$type", Icons.Outlined.FileOpen) { launch(type) }
                        if (item.audio) Action("在线匹配", enabled = !loading) {
                            read("歌词") {
                                val meta = MediaExtras.song(context, item)
                                MediaExtras.matchLyrics(meta.title.ifBlank { item.title }, meta.artist.ifBlank { item.film.actor })
                            }
                        }
                    }
                    if (item.audio) Text("匹配时向 LRCLIB 发送歌名和歌手。", style = typography.bodySmall)
                    else {
                        Text("支持 SRT、VTT、ASS 和 LRC。时间调整适用于外部文件。", style = typography.bodySmall)
                        TextButton({ state.dismissDrawer(); model.go(Screen.Ai) }) { Text("智能字幕") }
                    }
                }
                if (!messages) item {
                    OffsetControl(state.captionOffset) { state.captionOffset = it }
                    Action(if (connected) "停止实时字幕" else "实时字幕", Icons.Outlined.Subtitles) {
                        if (connected) service.captions.stop() else if (service.ijk != null) model.alert("实时字幕需先切换到 EXO") else liveConsent = true
                    }
                }
                if (messages) item {
                    Toggle("显示弹幕", state.searchStatus.ifBlank { state.commentStatus }.ifBlank { if (state.comments.isEmpty()) "尚未载入弹幕" else "已载入 ${state.comments.size} 条" }, state.showComments) { state.showComments = it }
                    if (!item.live) Entry("匹配在线弹幕",state.window?.let { "${it.match.title} · ${it.match.episode.title}" }
                        ?: "按片名、分集或 B 站编号选择",Icons.AutoMirrored.Outlined.ManageSearch) {
                        if (!loading) state.drawer = Drawer.Match
                    }
                    if (state.window != null) TextButton({ state.clearComments() }) { Text("停止在线加载") }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        Action("导入弹幕", Icons.Outlined.Forum) { launch("弹幕") }
                        if (state.request!=null) Action("取消匹配") { state.cancelMatch() }
                    }
                }
                item {
                    val type = when { item.audio -> "歌词"; messages -> "弹幕"; else -> "字幕" }
                    OutlinedTextField(term, { term = it.take(4096) }, Modifier.fillMaxWidth(), label = { Text("在线${type}地址") }, singleLine = true)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween,verticalAlignment = Alignment.CenterVertically) {
                        PasteButton { term = it.trim() }
                        Action("加载$type", enabled = !loading && term.web()) { read(type) {
                            if (messages) withContext(Dispatchers.IO) {
                                CommentPayload.decode(Net.read(term,limit=CommentPayload.LIMIT).bytes)
                            } else Net.read(term).text()
                        } }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (messages) item {
                    DanmakuControls(model,true,if (!item.live) ({ state.matchComments() }) else null)
                }
            }
            Drawer.Info -> {
                val video = service.exo?.videoFormat
                val audio = service.exo?.audioFormat
                val nativeQueue = service.ijk?.let { service.plan.ijkQueue(service.options.multiplier) }
                val rate = service.ijk?.bitrate() ?: service.bitrate.toLong()
                val metrics = listOf(
                    "播放核心" to service.options.engine.uppercase(),
                    "解码组件" to (service.ijk?.decoder() ?: service.decoderName),
                    "渲染方式" to if (service.videoSurface) "Surface" else "Texture",
                    "片源信号" to video?.let { PicturePolicy.signal(it).title }.orEmpty(),
                    "屏幕能力" to if (!item.audio) DisplayProfile.read(state.activity.window.decorView.display).label else "",
                    "画面处理" to if (item.audio) "" else when(service.pictureRoute) {
                        PictureRoute.CLARITY -> if (service.drewClarity) "双尺度清晰度增强" else "正在准备增强"
                        PictureRoute.TONE_MAP -> service.conversion
                        PictureRoute.DIRECT -> "直出 · 由解码器和系统处理"
                    },
                    "实际隧道模式" to if (service.exo?.isTunnelingEnabled == true) "开启" else "关闭",
                    "当前码率" to if (rate > 0) "${rate / 1000} kbps" else "",
                    "带宽估计" to if (service.exo != null && item.episode.url.web()) "${service.estimate / 1000} kbps" else "",
                    "解码输出" to service.ijk?.let { "${player.videoSize.width} × ${player.videoSize.height} · ${it.fps().toInt()} fps" }.orEmpty(),
                    "目标缓冲" to if (nativeQueue != null) "${nativeQueue.next} ms 恢复 · ${formatBytes(nativeQueue.bytes.toLong())} 上限"
                        else "${service.plan.min / 1000}–${service.plan.max / 1000} 秒 · ${formatBytes(service.targetBytes.toLong())}",
                    "再次缓冲" to "${service.stalls} 次",
                    "下一集" to if (service.prefetched) "已预存开头" else "",
                    "来源" to item.episode.url.label(), "分集" to item.title, "线路" to item.currentLine.name,
                    "时长" to if (item.live) "直播" else formatTime(state.duration),
                    "画面" to video?.let { "${it.width} × ${it.height} · ${it.sampleMimeType}" +
                        (if (it.frameRate>0) " · ${it.frameRate} fps" else "") }.orEmpty(),
                    "色彩" to video?.colorInfo?.toString().orEmpty(),
                    "音频" to audio?.let { "${it.sampleMimeType} · ${it.channelCount} 声道 · ${it.sampleRate} Hz" }.orEmpty(),
                    "缓冲" to formatTime(player.totalBufferedDuration),
                    "已渲染帧" to service.exo?.videoDecoderCounters?.renderedOutputBufferCount?.toString().orEmpty(),
                    "丢帧" to service.exo?.videoDecoderCounters?.droppedBufferCount?.toString().orEmpty())
                items(metrics.filter { it.second.isNotEmpty() }) { (name, value) ->
                    Text(name, style = typography.labelMedium, color = palette.onSurfaceVariant)
                    Text(value, style = typography.bodyMedium)
                }
            }
            Drawer.Tracks -> {
                if (item.streams.isNotEmpty()) {
                    item { Section("片源画质") }
                    items(item.streams.size) { index ->
                        val choice=item.streams[index]
                        val selected=choice.url==item.stream
                        Entry(choice.name,if(selected) "当前画质" else "从当前进度切换",
                            if(selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked) {
                            if(!selected) service.changeStream(item,choice)
                            state.dismissDrawer()
                        }
                    }
                }
                if (item.audioStreams.isNotEmpty()) {
                    item { Section("片源音质") }
                    items(item.audioStreams.size) { index ->
                        val choice=item.audioStreams[index]
                        val selected=choice.url==item.audioStream
                        Entry(choice.name,if(selected) "当前音质" else "原位切换音质",
                            if(selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked) {
                            if(!selected) service.changeAudioStream(item,choice)
                            state.dismissDrawer()
                        }
                    }
                }
                if (item.streams.isEmpty() && item.audioStreams.isEmpty() && service.quality.isEmpty)
                    item { Hint("媒体就绪后可在这里选择音轨和字幕。") }
                listOf(C.TRACK_TYPE_VIDEO to "清晰度", C.TRACK_TYPE_AUDIO to "音轨", C.TRACK_TYPE_TEXT to "内嵌字幕").forEach { (type, name) ->
                    val groups = service.quality.groups.filter { it.type == type }
                    val singleVideo=type==C.TRACK_TYPE_VIDEO && groups.sumOf { it.length }==1 && item.streams.size>1
                    if (groups.isNotEmpty() && !singleVideo) {
                        item {
                            Section(name, action = "自动") {
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                    .clearOverridesOfType(type).setTrackTypeDisabled(type, false).build()
                            }
                            if (type == C.TRACK_TYPE_TEXT) TextButton({
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build()
                            }) { Text("关闭内嵌字幕") }
                        }
                        groups.forEach { group ->
                            items(group.length) { i ->
                                val fmt = group.getTrackFormat(i)
                                val title = listOfNotNull(fmt.label, fmt.language, if (fmt.height > 0) "${fmt.height}p" else null,
                                    if (fmt.frameRate >= 48f) "${kotlin.math.round(fmt.frameRate).toInt()} fps" else null,
                                    if (PicturePolicy.nativeSignal(fmt)) PicturePolicy.signal(fmt).title else null,
                                    if (fmt.channelCount > 0) "${fmt.channelCount} 声道" else null,
                                    if (fmt.bitrate > 0) "${fmt.bitrate / 1000} kbps" else null).distinct().joinToString(" · ")
                                val supported = group.isTrackSupported(i)
                                Entry(title.ifBlank { "$name ${i+1}" }, if (supported) fmt.sampleMimeType.orEmpty() else "设备不支持此轨道",
                                    if (group.isTrackSelected(i)) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked) {
                                    if (supported) {
                                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                            .setTrackTypeDisabled(type, false)
                                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i)).build()
                                        if (type == C.TRACK_TYPE_TEXT) { state.subtitle = emptyList(); state.showText = true }
                                        state.dismissDrawer()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
@Composable private fun OffsetControl(value: Long, apply: (Long) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tool(Icons.Outlined.Remove, "提前半秒") { apply(value - 500) }
        Text("偏移 ${value / 1000f} 秒", Modifier.weight(1f), style = typography.bodyMedium)
        Tool(Icons.Outlined.Add, "推迟半秒") { apply(value + 500) }
        Tool(Icons.Outlined.RestartAlt, "重置偏移") { apply(0L) }
    }
}
