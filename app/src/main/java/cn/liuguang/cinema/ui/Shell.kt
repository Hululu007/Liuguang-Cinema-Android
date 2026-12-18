package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.delay

private data class Destination(val page: Screen,val depth: Int)
private val pageArrival = CubicBezierEasing(.05f,.7f,.1f,1f)
private val pageDeparture = CubicBezierEasing(.3f,0f,.8f,.15f)

@Composable fun CinemaShell(model: CinemaModel, activity: MainActivity) {
    val layout = LocalLayout.current
    val message by model.store.errors.collectAsState()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val offset = with(density) { 22.dp.roundToPx() }
    val micro = with(density) { 12.dp.roundToPx() }
    val canvas = LocalCanvas.current
    val notices = remember { SnackbarHostState() }
    val holder = rememberSaveableStateHolder()
    val player = model.screen == Screen.Player
    val atRoot = model.stack.size == 1
    val headerNotice = !layout.tv && layout.wide && model.screen == Screen.Home && !activity.inPip &&
        (notices.currentSnackbarData?.visuals?.message?.length ?: 0) <= 14 && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.24f
    BackHandler(!player && (model.stack.size > 1 || model.root != Screen.Home || model.picker)) { model.back() }
    var noticePage by remember { mutableStateOf<Screen?>(null) }
    LaunchedEffect(model.screen) {
        // Don't let an old page's confirmation cover buttons on the destination.
        if (noticePage != null && noticePage != model.screen) notices.currentSnackbarData?.dismiss()
    }
    LaunchedEffect(model.message, message) {
        val value = model.message.ifEmpty { message }
        if (value.isNotEmpty()) {
            notices.currentSnackbarData?.dismiss()
            noticePage = if (message.isBlank()) model.screen else null
            notices.showSnackbar(value, duration = SnackbarDuration.Short)
            if (model.message == value) model.message = ""
            if (message == value) model.store.errors.value = ""
        }
    }
    val keyShortcuts = Modifier.onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown || player) false else when {
            (it.isCtrlPressed && it.key in listOf(Key.K, Key.F)) || it.key == Key.Search -> { model.go(Screen.Search); true }
            it.key == Key.F5 && model.screen == Screen.Home -> { model.load(); true }
            it.key == Key.Escape -> model.back()
            else -> false
        }
    }
    val theatre = layout.tv && layout.rail
    val tvRoot = theatre && atRoot
    val tvHome = tvRoot && model.screen == Screen.Home
    val tvFocus = remember(theatre) { if(theatre) TvFocus() else null }
    val dock = atRoot && !theatre && !player
    var dockRetained by remember { mutableStateOf(dock) }
    LaunchedEffect(dock) {
        if (dock) dockRetained = true
        else {
            delay(if (layout.reduce) 16 else 210)
            dockRetained = false
        }
    }
    val page = rememberPageLayer((dock || dockRetained) && model.ready)
    // Pause offscreen GPU backdrop re-recording while a screen transition is animating so 120Hz stays silky.
    LaunchedEffect(model.screen, model.stack.size, page) {
        if (page == null) return@LaunchedEffect
        page.paused = true
        delay(235)
        page.paused = false
    }
    val dockSpace = if (dock && layout.tablet && layout.rail) {
        val engine by PlaybackService.instance.collectAsState()
        if (engine?.current?.audio == true) 158.dp else 88.dp
    } else 0.dp
    // Each destination owns its top inset while the outgoing page is still visible.
    // Moving the entire shell here made the source jump by the height of the status bar.
    // Root lists extend behind the floating dock and the gesture handle. Child pages
    // own their bottom inset so navigating never changes the exiting list's height.
    val insets = if (!layout.rail) WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal) else WindowInsets.safeDrawing
    val returnFromPlayer = remember { Animatable(1f) }
    LaunchedEffect(player,layout.reduce,theatre) {
        when {
            layout.reduce || theatre -> returnFromPlayer.snapTo(1f)
            player -> returnFromPlayer.snapTo(if (layout.reduce) 1f else .92f)
            returnFromPlayer.value != 1f -> returnFromPlayer.animateTo(1f,tween(190,easing=pageArrival))
        }
    }
    val frame = if (player || tvHome || theatre && model.screen==Screen.Detail) Modifier else Modifier.windowInsetsPadding(insets)
        .padding(horizontal = layout.safeTv, vertical = layout.safeTv * .5f).imePadding()
    Box(Modifier.fillMaxSize().then(keyShortcuts).then(frame)) {
        if (!model.ready) CircularProgressIndicator(Modifier.align(Alignment.Center))
        else if (player) PlayerScreen(model, activity)
        else Row(Modifier.fillMaxSize().graphicsLayer {
            alpha = returnFromPlayer.value
            translationY = (1f-alpha)*offset*.55f
        }.pageLayer(page).padding(bottom=dockSpace)) {
            Column(Modifier.weight(1f).then(if(tvRoot && !tvHome) Modifier.padding(top=layout.tvBarHeight) else Modifier)) {
                Box(Modifier.weight(1f)) {
                    SharedTransitionLayout(Modifier.fillMaxSize()) {
                    val covers = this
                    AnimatedContent(Destination(model.screen,model.stack.size), modifier = Modifier.fillMaxSize(),contentKey = { it.page },
                        transitionSpec = {
                            if (layout.reduce) EnterTransition.None togetherWith ExitTransition.None
                            else {
                                val tabs = initialState.depth == 1 && targetState.depth == 1
                                val forward = targetState.depth >= initialState.depth
                                val sign = if (tabs) {
                                    if (Screen.primary.indexOf(targetState.page) > Screen.primary.indexOf(initialState.page)) 1 else -1
                                } else if (forward) 1 else -1
                                // Zero-delay overlapping motion: incoming page begins immediately with emphasized deceleration.
                                val enterFade = fadeIn(tween(175, easing = pageArrival))
                                val leaveFade = fadeOut(tween(130, easing = pageDeparture))
                                val spec = when {
                                    tabs -> (fadeIn(tween(160, easing = pageArrival)) +
                                        slideInHorizontally(tween(160, easing = pageArrival)) { sign * micro }) togetherWith
                                        (fadeOut(tween(140, easing = pageDeparture)) +
                                            slideOutHorizontally(tween(140, easing = pageDeparture)) { -sign * micro })
                                    targetState.page == Screen.Search -> (enterFade + slideInVertically(tween(205, easing = pageArrival)) { -offset }) togetherWith leaveFade
                                    initialState.page == Screen.Search && !forward -> enterFade togetherWith
                                        (leaveFade + slideOutVertically(tween(150, easing = pageDeparture)) { -offset })
                                    forward -> (enterFade + slideInHorizontally(tween(240, easing = pageArrival)) { minOf(it / 5, offset * 4) }) togetherWith
                                        (leaveFade + scaleOut(tween(195, easing = pageArrival), targetScale = .968f))
                                    else -> (fadeIn(tween(190, easing = pageArrival)) +
                                        scaleIn(tween(235, easing = pageArrival), initialScale = .985f)) togetherWith
                                        (fadeOut(tween(180, easing = pageDeparture)) +
                                            slideOutHorizontally(tween(215, easing = pageArrival)) { minOf(it / 4, offset * 4) })
                                }
                                spec.apply { targetContentZIndex = if (forward) 1f else -1f }
                            }
                        }, label = "页面") { destination ->
                            val screen = destination.page
                        val source = remember(screen) { if (screen == Screen.Detail) model.stack.getOrNull(destination.depth-2) else null }
                        val route = remember(screen,this,covers) { CoverRoute(screen,source,covers,this) }
                        CompositionLocalProvider(LocalCoverRoute provides route,LocalTvFocus provides tvFocus) {
                        holder.SaveableStateProvider(screen.name) {
                            val status = if (layout.rail || screen.underStatusBar(layout)) Modifier
                                else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                            val bottom = if (!layout.rail && (destination.depth > 1 || screen !in Screen.primary))
                                Modifier.windowInsetsPadding(phoneBottom) else Modifier
                            val sliding = destination.depth > 1 || screen !in Screen.primary
                            val bleed = if (sliding && !(theatre && screen == Screen.Detail)) Modifier.drawBehind {
                                drawRect(canvas)
                            } else Modifier
                            Box(Modifier.fillMaxSize().then(bleed).then(status).then(bottom)) {
                            when (screen) {
                                Screen.Home -> CompositionLocalProvider(LocalCatalogNotice provides if (headerNotice) notices else null) { Home(model) }
                                Screen.Sources -> Sources(model)
                                Screen.Search -> Search(model)
                                Screen.Detail -> Detail(model)
                                Screen.Live -> Live(model)
                                Screen.Library, Screen.Local, Screen.Music -> Library(model,screen)
                                Screen.Mine -> Mine(model)
                                Screen.Settings -> Preferences(model)
                                Screen.PlayerSettings -> PlayerSettings(model)
                                Screen.Link -> LinkGuide(model)
                                Screen.Downloads -> Downloads(model)
                                Screen.Cloud, Screen.Server -> Cloud(model, screen)
                                Screen.Bili -> Bili(model)
                                Screen.Widgets -> Widgets(model)
                                Screen.Channel -> Channels(model)
                                Screen.Cast -> Cast(model)
                                Screen.Ai, Screen.Caption -> CaptionSettings(model, screen)
                                Screen.Data -> LocalData(model)
                                Screen.SystemAdapt -> SystemAdapt(model)
                                Screen.About -> About(model)
                                Screen.Player -> Unit
                            }
                            }
                        }
                        }
                    }
                    }
                }

            }
        }
        if (model.ready && tvRoot && tvFocus != null) TvNavigation(model,tvFocus)
        if (model.ready && !theatre && !player) {
            androidx.compose.animation.AnimatedVisibility(dock,Modifier.align(Alignment.BottomCenter),
                enter=if (layout.reduce) EnterTransition.None else fadeIn(tween(165, easing = pageArrival)) +
                    slideInVertically(tween(205, easing = pageArrival)) { it / 2 },
                exit=if (layout.reduce) ExitTransition.None else fadeOut(tween(115, easing = pageDeparture)) +
                    slideOutVertically(tween(145, easing = pageDeparture)) { it / 2 }
            ) { PhoneDock(model,page) }
        }
        if (model.picker) SourcePicker(model)
        if (model.promptTvPush) TvPushDialog(model)
        if (model.ready && !activity.inPip && !player) model.directoryRequest?.let { DirectoryReview(model,it) }
        if (model.ready && !activity.inPip && !player) model.biliVerification?.let { BiliVerificationSheet(model, it) }
        if (model.ready && !activity.inPip && !player) model.spiderAction?.let { SpiderActionSheet(model, it) }
        val shared = model.shareInput
        if (shared != null) key(shared) { ShareSheet(model,shared) }
        else if (model.pendingShare.isNotEmpty() && CloudShare.parse(model.pendingShare) != null) {
            LaunchedEffect(model.pendingShare) {
                model.shareInput = model.pendingShare
                model.pendingShare = ""
                model.promptStream = false
            }
        } else if (model.promptStream || MagnetStream.isMagnet(model.pendingShare)) OpenStream(model, model.pendingShare)
        else if (model.pendingShare.isNotBlank()) {
            val raw = model.pendingShare
            val isMedia = raw.mediaUrl()
            val title = if (isMedia) "打开分享的媒体" else "导入分享的仓库"
            val origin = "来源 · " + raw.label()
            val action = if (isMedia) "播放" else "导入"
            val dismiss = { model.pendingShare = "" }
            if (raw.web() || raw.mediaUrl()) {
                fun open() {
                if (raw != model.pendingShare) return
                model.pendingShare = ""
                if (isMedia) model.play(Playback(singleFilm(raw.label(), raw, if ('?' in raw) "ephemeral:direct" else "direct")))
                else if (raw.web()) { model.go(Screen.Sources); model.importSource(raw) }
                else model.alert("只接受媒体或仓库的 http 和 https 地址")
            }
            if (android.os.Build.VERSION.SDK_INT >= 37 && LocalNetwork.address(raw)) key(raw) {
                Form(title,dismiss) {
                    Text(origin,style=typography.bodyMedium)
                    val network = localAccess("此链接位于本地网络。允许访问后仍需确认打开。")
                    Buttons {
                        Action("取消",onClick = dismiss)
                        Action(action,primary=true,enabled=network,onClick=::open)
                    }
                }
            } else Confirm(title,origin,action,dismiss,::open)
            } else {
                LaunchedEffect(raw) {
                    if (raw != model.pendingShare) return@LaunchedEffect
                    model.pendingShare = ""
                    model.searchFor(raw.take(128), "")
                }
            }
        }
        if (!activity.inPip && !headerNotice) {
            if(tvHome) SnackbarHost(notices,Modifier.align(Alignment.CenterEnd).padding(end=layout.safeTv)
                .widthIn(max=layout.width*.42f))
            else SnackbarHost(notices, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(phoneBottom)
                .padding(bottom = if (dock) 85.dp else 12.dp))
        }
    }
}
