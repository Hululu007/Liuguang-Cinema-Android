package cn.liuguang.cinema.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.layout.layout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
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
import kotlinx.coroutines.flow.collect

// Root tabs use one entry in the stack. A tab change moves only the horizontal strip.
private data class Destination(val page: Screen?,val depth: Int,val origin: MenuOrigin?)

internal fun Modifier.pageInput(active: Boolean): Modifier = if (active) this else
    clearAndSetSemantics { hideFromAccessibility() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

internal enum class ShellMotion(val direction: Int) { None(0), Peer(0), Forward(1), Backward(-1) }

internal const val playerTransitionMs = 210
internal const val parentRecedeDepth = .978f
internal const val cardParentRecedeDepth = .958f

internal fun playerMotionDuration(reduced: Boolean): Int = if (reduced) 0 else playerTransitionMs
internal fun playerTransitionAlpha(progress: Float): Float = progress.coerceIn(0f, 1f)
internal fun playerTransitionScale(progress: Float): Float = .985f + .015f * progress.coerceIn(0f, 1f)
internal fun parentRecedeScale(progress: Float): Float = parentRecedeScale(progress, null)
internal fun parentRecedeScale(progress: Float, style: TransitionStyle?): Float {
    val depth = if (style == TransitionStyle.Card) cardParentRecedeDepth else parentRecedeDepth
    return 1f - (1f - depth) * progress.coerceIn(0f, 1f)
}
internal fun parentRecedeShade(progress: Float): Float = parentRecedeShade(progress, null)
internal fun parentRecedeShade(progress: Float, style: TransitionStyle?): Float {
    val peak = when (style) {
        TransitionStyle.Card -> .18f
        TransitionStyle.Menu, TransitionStyle.Pill -> .14f
        null -> .16f
    }
    return peak * progress.coerceIn(0f, 1f)
}
internal fun parentRecedeBlurDp(progress: Float, style: TransitionStyle?): Float {
    val p = progress.coerceIn(0f, 1f)
    val peak = when (style) {
        TransitionStyle.Card -> 9.5f
        TransitionStyle.Menu, TransitionStyle.Pill -> 5f
        null -> 0f
    }
    return peak * p
}

internal fun shellMotion(from: Screen, fromDepth: Int, to: Screen, toDepth: Int, reduced: Boolean): ShellMotion = when {
    reduced || from == to || from == Screen.Player || to == Screen.Player -> ShellMotion.None
    fromDepth == toDepth -> ShellMotion.Peer
    toDepth > fromDepth -> ShellMotion.Forward
    else -> ShellMotion.Backward
}

internal fun peerDirection(from: Screen,to: Screen): Int =
    if (Screen.primary.indexOf(to) < Screen.primary.indexOf(from)) -1 else 1

@Composable fun CinemaShell(model: CinemaModel, activity: MainActivity) {
    val layout = LocalLayout.current
    val message by model.store.errors.collectAsState()
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val reduced = layout.reduce || durationScale?.scaleFactor == 0f
    val canvas = LocalCanvas.current
    val notices = remember { SnackbarHostState() }
    val holder = rememberSaveableStateHolder()
    val player = model.screen == Screen.Player
    val browsing = !player && model.playingVisible && model.playback?.audio==false
    val inline = if (browsing) {
        val revision by model.store.revision.collectAsState()
        remember(revision) { model.store.flag("player.inline",true) }
    } else false
    LaunchedEffect(browsing,inline) {
        if (browsing && !inline) {
            // Disabling the inline player must not leave an invisible video running.
            if (Screen.Player in model.stack) {
                PlaybackService.instance.value?.let { it.persist(); it.player.pause() }
            } else model.endVideo()
        }
    }
    // Keep the stage composed from entry through the last exit frame so the decoder
    // surface is never recreated mid-transition. Reduced motion cuts immediately.
    val playerPhase = remember { Animatable(if (player) 1f else 0f) }
    var stageHeld by remember { mutableStateOf(player || inline) }
    var browseHeld by remember { mutableStateOf(!player) }
    LaunchedEffect(player, reduced, inline) {
        if (reduced) {
            playerPhase.snapTo(if (player) 1f else 0f)
            stageHeld = player || inline
            browseHeld = !player
            return@LaunchedEffect
        }
        if (player) {
            stageHeld = true
            browseHeld = true
            playerPhase.animateTo(1f, tween(playerTransitionMs, easing = pageEase))
            browseHeld = false
        } else {
            browseHeld = true
            if (playerPhase.value > 0f) playerPhase.animateTo(0f, tween(playerTransitionMs, easing = returnEase))
            else playerPhase.snapTo(0f)
            stageHeld = false
        }
    }
    val atRoot = model.stack.size == 1
    val headerNotice = !layout.tv && layout.wide && model.screen == Screen.Home && !activity.inPip &&
        (notices.currentSnackbarData?.visuals?.message?.length ?: 0) <= 14 && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.24f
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
    // Restoring on DOWN would send its UP to the newly restored player.
    val keyShortcuts = Modifier.tvRelease(model.playback,enabled=inline && !player) {
        model.returnToPlayer()
    }.onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown || player) false else when {
            layout.tv && model.screen == Screen.Search && it.key in listOf(Key.Search,Key.Escape) -> false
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
    val menus = remember(model) { MenuNavigation { model.screen } }
    val path = model.stack.toList()
    val root = path.first()
    val destination = remember(path,reduced) {
        Destination(path.last().takeUnless { path.size == 1 },path.size,menus.resolve(path,reduced))
    }
    val seek = remember { SeekableTransitionState(destination) }
    val navigation = rememberTransition(seek,label="页面")
    val shellNow = shellMotion(
        navigation.currentState.page ?: root, navigation.currentState.depth,
        navigation.targetState.page ?: root, navigation.targetState.depth, reduced)
    val activeOrigin = navigation.targetState.origin ?: navigation.currentState.origin
    val recedeStyle = activeOrigin?.style
    // Bound to the exact same SeekableTransitionState as pageTravel so predictive back
    // un-blurs and rises the background 1-to-1 with the user's finger.
    val recede = navigation.animateFloat(transitionSpec = {
        pageTiming(targetState.depth > 1, layout.tv, false, activeOrigin != null, recedeStyle)
    }, label = "父页退让") { state ->
        if (!reduced && !layout.tv && state.depth > 1) 1f else 0f
    }
    val surface = LocalHeaderSurface.current
    if (player || (destination.page != null && navigation.currentState == destination &&
            navigation.targetState == destination)) SideEffect { surface?.top = model.screen }
    val scope = rememberCoroutineScope()
    var rollback by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(destination,reduced) {
        rollback?.cancel()
        val motion = shellMotion(seek.currentState.page ?: root,seek.currentState.depth,
            destination.page ?: root,destination.depth,reduced)
        if ((motion == ShellMotion.None && seek.targetState == seek.currentState) || reduced || player ||
            seek.currentState.page == Screen.Player) seek.snapTo(destination)
        else {
            // The elapsed time of the first composition is not part of the animation.
            // Preserve progress when reversing or completing a predictive gesture.
            if (seek.currentState == seek.targetState && seek.currentState != destination) {
                // Start the reveal on the first composition instead of drawing
                // the unchanged origin again while the seek clock attaches.
                seek.seekTo(.020f,destination)
            }
            seek.animateTo(destination)
        }
    }
    PredictiveBackHandler(!player && (model.stack.size > 1 || model.root != Screen.Home || model.picker)) { progress ->
        activity.onInteractionStart?.invoke()
        rollback?.cancel()
        val start = model.stack.toList()
        val picking = model.picker
        val canSeek = !reduced && model.canPreviewPop() && seek.currentState == destination
        val preview = if (canSeek) {
            val parent = start.dropLast(1)
            Destination(parent.last().takeUnless { parent.size == 1 },parent.size,menus.preview(parent))
        } else null
        var sought = false
        fun unchanged() = model.stack.toList() == start && model.picker == picking
        fun restore() {
            if (!sought || !unchanged() || preview != seek.targetState) return
            rollback = scope.launch {
                val from = seek.fraction
                val initial = withFrameNanos { it }
                var elapsed = 0f
                while (elapsed < 1f && unchanged() && seek.targetState == preview) {
                    elapsed = withFrameNanos { ((it-initial)/140_000_000f).coerceIn(0f,1f) }
                    seek.seekTo(from*(1f-panelEase.transform(elapsed)),preview)
                }
                if (unchanged() && seek.targetState == preview) seek.snapTo(destination)
            }
        }
        try {
            progress.collect { event ->
                if (preview != null && unchanged()) {
                    sought = true
                    seek.seekTo(backTime(event.progress),preview)
                }
            }
            if (unchanged()) model.back() else restore()
        } catch (cancel: CancellationException) {
            restore()
            throw cancel
        }
    }
    val keepRoot = LocalInteractiveFrames.current && !layout.rail && path.size == 2 && !player
    val showRoot = atRoot || navigation.currentState.depth == 1 || navigation.targetState.depth == 1
    val dockRetained = !theatre && (keepRoot || showRoot)
    val page = rememberPageLayer(dockRetained && model.ready && !player)
    // Keep the live layer underneath the dock for the full return, including the last frame.
    val density = LocalDensity.current
    val dockHeight = remember(layout.width,layout.height,density.density,density.fontScale) { mutableStateOf(0.dp) }
    val dockSpace = if (dockRetained && layout.tablet && layout.rail) {
        dockHeight.value.takeIf { it > 0.dp } ?: 88.dp
    } else 0.dp
    // Each destination owns its top inset while the outgoing page is still visible.
    // Moving the entire shell here made the source jump by the height of the status bar.
    // Root lists extend behind the floating dock and the gesture handle. Child pages
    // own their bottom inset so navigating never changes the exiting list's height.
    val insets = if (!layout.rail) WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal) else WindowInsets.safeDrawing
    // TV overscan belongs to the content, not the entire window. The moving
    // surface and its parent keep the same full bounds through a push or pop.
    val safeFrame = Modifier.windowInsetsPadding(insets)
        .padding(horizontal = layout.safeTv, vertical = layout.safeTv * .5f).imePadding()
    val frame = if (player || theatre) Modifier else safeFrame
    // Prepare the same scene that will be revealed, with the same constraints and
    // saveable state. Reparenting a movable LazyColumn on tap forced a second pass.
    var prepared by remember(model) { mutableStateOf(false) }
    val capacity = if (LocalInteractiveFrames.current && !layout.rail && !reduced && !layout.tv &&
        model.ready && !player) phoneCapacity() else 0
    val canPrepare = capacity > 0
    // Keep the parent placed across a single push. A draw gate omits covered
    // content without detaching its lazy lists or re-placing the dock on pop.
    // A hardware backing is useful only with enough headroom, at a bounded size.
    val backing = if (capacity < 5) Modifier else {
        val beneath = navigation.currentState.depth != 1 || navigation.targetState.depth != 1
        Modifier.graphicsLayer {
            compositingStrategy = if (beneath && size.width*size.height <= 5_000_000f)
                CompositingStrategy.Offscreen else CompositingStrategy.Auto
        }
    }
    // Android releases the RenderNode backing if it isn't drawn for a frame.
    // For the stationary Mine menu retain it across the first push, including
    // the fully covered interval. Never keep a playing or scrolling feed live.
    val keepMenuBacking = capacity >= 5 && keepRoot && root == Screen.Mine &&
        with(density) { layout.width.toPx() * layout.height.toPx() <= 5_000_000f }
    val preparing = canPrepare && root == Screen.Mine && atRoot && !model.picker
    LaunchedEffect(canPrepare,model) {
        if (canPrepare) {
            delay(330)
            activity.awaitUiIdle()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                cachePlayerChoices(model.store)
            }
        }
    }
    // Reuse the measured settings list on the return to Mine. Tearing it
    // down after a pop and building it again on an idle timer races the next
    // tap. Keep one list only, never during player, low-memory or TV sessions.
    LaunchedEffect(canPrepare,root,preparing,navigation.currentState.page,navigation.targetState.page) {
        if (!canPrepare || root != Screen.Mine) {
            prepared = false
        } else if (navigation.currentState.page == Screen.Settings || navigation.targetState.page == Screen.Settings) {
            prepared = true
        } else if (preparing && !prepared) {
            delay(365)
            activity.awaitUiIdle()
            if (model.screen == Screen.Mine && !model.picker) prepared = true
        }
    }
    val scene = @Composable { screen: Screen, isRoot: Boolean ->
        holder.SaveableStateProvider(screen.name) {
            val hasDock = !theatre && isRoot
            val status = if (layout.rail || screen.underStatusBar(layout)) Modifier
                else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            val bottom = if (!layout.rail && !isRoot) Modifier.windowInsetsPadding(phoneBottom) else Modifier
            val tvContent = if (theatre && screen != Screen.Home && screen != Screen.Detail) safeFrame else Modifier
            val bleed = if (!isRoot && !(theatre && screen == Screen.Detail)) Modifier.drawBehind {
                drawRect(canvas)
            } else Modifier
            Box(Modifier.fillMaxSize()
                .padding(bottom = if (hasDock) dockSpace else 0.dp)
                .then(bleed).then(tvContent).then(status).then(bottom)) {
                when (screen) {
                    Screen.Home -> CompositionLocalProvider(LocalCatalogNotice provides if (headerNotice) notices else null) { Home(model) }
                    Screen.Sources -> Sources(model)
                    Screen.Search -> if (layout.tv) TvSearch(model) else Search(model)
                    Screen.Folder -> FolderPage(model)
                    Screen.Detail -> Detail(model)
                    Screen.Live -> Live(model)
                    Screen.Library, Screen.History, Screen.Favorites, Screen.Local, Screen.Music -> Library(model,screen)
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
    Box(Modifier.fillMaxSize().then(keyShortcuts).then(frame)) {
        if (!model.ready) CircularProgressIndicator(Modifier.align(Alignment.Center))
        else if (!player || browseHeld) Row(Modifier.fillMaxSize().graphicsLayer {
            val phase = playerTransitionAlpha(playerPhase.value)
            alpha = 1f - phase
            val s = 1f - .012f * phase
            scaleX = s
            scaleY = s
        }) {
            Column(Modifier.weight(1f).then(if(tvRoot && !tvHome) Modifier.padding(top=layout.tvBarHeight) else Modifier)) {
                Box(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxSize().onPlaced { menus.container = it }) {
                        // The tab strip stays under the child scene. Retain only the immediate
                        // menu on capable devices. Covered pages never receive input.
                        if (showRoot || keepRoot) {
                            CompositionLocalProvider(LocalTvFocus provides tvFocus,LocalDockHeight provides dockHeight,
                                LocalMenuNavigation provides if (reduced) null else menus) {
                                Box(Modifier.fillMaxSize().graphicsLayer {
                                    val amount = if (reduced || layout.tv || shellNow == ShellMotion.Peer) 0f
                                        else recede.value.coerceIn(0f, 1f)
                                    val s = parentRecedeScale(amount, recedeStyle)
                                    scaleX = s
                                    scaleY = s
                                    val blurPx = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                                        (showRoot || keepMenuBacking) && amount > .005f) {
                                        parentRecedeBlurDp(amount, recedeStyle).dp.toPx()
                                    } else 0f
                                    renderEffect = if (blurPx >= .5f) BlurEffect(blurPx, blurPx, TileMode.Clamp) else null
                                }.drawWithContent {
                                    drawContent()
                                    val amount = if (reduced || layout.tv || shellNow == ShellMotion.Peer) 0f
                                        else recede.value.coerceIn(0f, 1f)
                                    if (amount > 0f) drawRect(Color.Black, alpha = parentRecedeShade(amount, recedeStyle))
                                }) {
                                    Box(Modifier.fillMaxSize().drawWithContent {
                                        if (showRoot || keepMenuBacking) drawContent()
                                    }.then(backing).pageInput(atRoot)) {
                                        val strip = remember { PageStrip(root) }
                                        if (atRoot && navigation.currentState.depth == 1 && navigation.targetState.depth == 1) {
                                            LaunchedEffect(strip,surface) {
                                                snapshotFlow { strip.slide.foremost() }.collect { surface?.top = it }
                                            }
                                        }
                                        JoinedPages(root,Screen.primary,Modifier.fillMaxSize().pageLayer(page),
                                            enabled=atRoot,strip=strip,
                                            retained=rememberPhoneTabs(model,strip,atRoot && !model.picker),
                                            reduced=reduced,onSwipe={ next ->
                                                if (model.stack.size == 1 && !model.picker) model.go(next)
                                            }) { tab -> scene(tab,true) }
                                        if (!theatre) Box(Modifier.align(Alignment.BottomCenter).onSizeChanged {
                                            dockHeight.value = with(density) { it.height.toDp() }
                                        }) { PhoneDock(model,page,strip) }
                                    }
                                }
                            }
                        }
                        val fixedSettings = canPrepare && root == Screen.Mine
                        val openingSettings = navigation.targetState.let { it.page == Screen.Settings && it.depth == 2 }
                        val closingSettings = navigation.currentState.let { it.page == Screen.Settings && it.depth == 2 }
                        val showSettings = openingSettings || closingSettings
                        // A prepared settings list belongs to the Mine root, not to
                        // an unrelated shortcut. Dropping it on a push and measuring
                        // it again on the first back frame stalled every other menu.
                        val retainSettings = prepared && path.size <= 2 &&
                            navigation.targetState.depth <= 2 && navigation.currentState.depth <= 2
                        if (fixedSettings && (showSettings || retainSettings ||
                                destination.page == Screen.Settings && destination.depth == 2)) {
                            // Own the same seekable clock as other child pages. A deeper
                            // child always travels above this stationary menu surface.
                            val origin = when {
                                openingSettings -> navigation.targetState.origin
                                closingSettings -> navigation.currentState.origin
                                else -> destination.origin
                            }?.takeIf { it.parent == root }
                            val progress = navigation.animateFloat(transitionSpec = {
                                pageTiming(targetState.depth > 1,false,false,origin != null)
                            },label="设置行程") {
                                if (it.depth > 2 || it.depth == 2 && it.page == Screen.Settings) 1f else 0f
                            }
                            val active = openingSettings && model.screen == Screen.Settings
                            val pageMotion = Modifier.pageTravelLayer(progress,false,1,origin,Screen.Settings,root,showSettings)
                            CompositionLocalProvider(LocalTvFocus provides tvFocus,
                                LocalMenuNavigation provides if (reduced) null else menus) {
                                Box(Modifier.fillMaxSize().layout { child,limits ->
                                    val measured = child.measure(limits)
                                    layout(measured.width,measured.height) { if (showSettings) measured.place(0,0) }
                                }.then(pageMotion).pageInput(active)) {
                                    scene(Screen.Settings,false)
                                }
                            }
                        }
                        navigation.AnimatedContent(
                            modifier = Modifier.fillMaxSize(),
                            contentKey = { it.page },
                            transitionSpec = {
                                val motion = shellMotion(initialState.page ?: root,initialState.depth,
                                    targetState.page ?: root,targetState.depth,reduced)
                                // A retained page supplies a static backdrop only. The one moving layer
                                // uses the visibility transition clock in pageTravel, including reversals.
                                val hold = if (motion == ShellMotion.None) ExitTransition.None
                                    else ExitTransition.KeepUntilTransitionsFinished
                                (EnterTransition.None togetherWith hold).apply {
                                    targetContentZIndex = targetState.depth.toFloat()
                                }.using(null)
                            }
                        ) { destination ->
                            val screen = destination.page ?: return@AnimatedContent
                            if (fixedSettings && screen == Screen.Settings && destination.depth == 2)
                                return@AnimatedContent
                            // Keep the page beneath a freshly opened player visible while the
                            // stage fades in. The player route itself has no scene content.
                            val shown = if (screen == Screen.Player && player && browseHeld)
                                model.stack.lastOrNull { it != Screen.Player } ?: screen
                            else screen
                            val active = destination == navigation.targetState
                            val previous = navigation.currentState
                            val target = navigation.targetState
                            val from = previous.page ?: root
                            val to = target.page ?: root
                            val motion = shellMotion(from,previous.depth,to,target.depth,reduced)
                            val moving = motion.moves(active) && (active || previous == destination)
                            val parent = if (motion == ShellMotion.Backward) to else from
                            val origin = destination.origin?.takeIf { it.parent == parent && motion != ShellMotion.Peer }
                            // Keep the same layer node through the settled frame. Reattaching
                            // it on Back forces the complete page display list to be recorded again.
                            val reveal = Modifier.pageTravel(this,motion,peerDirection(from,to),origin,shown,parent,moving)
                            CompositionLocalProvider(LocalTvFocus provides tvFocus,
                                LocalMenuNavigation provides if (reduced) null else menus) {
                                Box(Modifier.fillMaxSize().then(reveal).pageInput(active && shown == model.screen)) {
                                    scene(shown,shown == root)
                                }
                            }
                        }
                    }
                }

            }
        }
        if (model.ready && tvRoot && tvFocus != null) {
            Box(if (tvHome) Modifier else safeFrame) { TvNavigation(model,tvFocus) }
        }
        if (model.ready && (player || inline || stageHeld)) {
            val offset=if (dock) dockHeight.value.takeIf { it>0.dp } ?: 85.dp else 0.dp
            val miniScale by animateFloatAsState(
                if (inline && !player) 1f else if (player) 1f else .92f,
                if (reduced) tween(0) else spring(dampingRatio = .82f, stiffness = Spring.StiffnessMediumLow),
                label = "小窗缩放"
            )
            Box(Modifier.fillMaxSize().graphicsLayer {
                val phase = playerTransitionAlpha(playerPhase.value)
                val mini = inline && !player
                alpha = if (mini) 1f else phase
                val s = if (mini) miniScale else playerTransitionScale(phase)
                scaleX = s
                scaleY = s
            }) {
                VideoStage(model,activity,inline && !activity.inPip,offset)
            }
        }
        if (model.picker) SourcePicker(model)
        if (model.promptTvPush) TvPushDialog(model)
        if (model.ready && !activity.inPip && !player) model.wallpaper?.let { film ->
            key(film.identity) { WallpaperPreview(model,film) }
        }
        if (model.ready && !activity.inPip && !player) model.directoryRequest?.let { DirectoryReview(model,it) }
        if (model.ready && !activity.inPip) model.biliVerification?.let { BiliVerificationSheet(model, it) }
        if (model.ready && !activity.inPip) model.spiderAction?.let { SpiderActionSheet(model, it) }
        if (model.ready && !activity.inPip) model.biliPrompt?.let { prompt ->
            key(prompt) { BiliAuthorization(model,prompt,activity) }
        }
        if (model.ready && !activity.inPip) model.outgoingShare?.let { draft ->
            key(draft) { OutgoingShareSheet(model,draft,activity) }
        }
        val shared = model.viewingShare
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
        if (model.ready && !activity.inPip) SiteAccountDialogs(model)
        if (model.ready && !activity.inPip && !player) model.updateDialogOffer?.let { offer ->
            key(offer.tag) { UpdateOfferDialog(model, offer) }
        }
        if (!activity.inPip && !headerNotice) {
            if(tvHome) SnackbarHost(notices,Modifier.align(Alignment.CenterEnd).padding(end=layout.safeTv)
                .widthIn(max=layout.width*.42f))
            else SnackbarHost(notices,Modifier.align(Alignment.BottomCenter)
                .then(if (dock && dockHeight.value > 0.dp) Modifier.padding(bottom=dockHeight.value)
                    else Modifier.windowInsetsPadding(phoneBottom).padding(bottom=if (dock) 85.dp else 12.dp)))
        }
    }
}
