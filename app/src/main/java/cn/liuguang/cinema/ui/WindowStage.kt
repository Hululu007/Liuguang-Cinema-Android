package cn.liuguang.cinema.ui

import android.app.Activity
import android.content.ContextWrapper
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal enum class FoldPosture { Flat, HalfOpenedBook, HalfOpenedTabletop }

internal data class FoldOpticsState(
    val present: Boolean = false,
    val posture: FoldPosture = FoldPosture.Flat,
    val vertical: Boolean = true,
    val creaseStartDp: Dp = 0.dp,
    val creaseEndDp: Dp = 0.dp
) {
    val halfOpened: Boolean get() = posture != FoldPosture.Flat
    val creaseCenterDp: Dp get() = (creaseStartDp + creaseEndDp) * .5f
}

internal val LocalFoldOptics = staticCompositionLocalOf { FoldOpticsState() }

/** Positions are window-relative. Insets are consumed only by the pane touching that edge. */
internal data class Fold(val vertical: Boolean,val start: Dp,val end: Dp, val halfOpened: Boolean = false) {
    val posture: FoldPosture get() = when {
        !halfOpened -> FoldPosture.Flat
        vertical -> FoldPosture.HalfOpenedBook
        else -> FoldPosture.HalfOpenedTabletop
    }
    fun valid(w: Dp,h: Dp): Boolean {
        val extent = if (vertical) w else h
        val across = if (vertical) h else w
        val minimum = if (vertical) 230.dp else 152.dp
        return across >= 224.dp && start >= minimum && end >= start && extent-end >= minimum
    }
    fun area(layout: Layout) = if (vertical) layout.copy(width = layout.width-end) else layout.copy(height = layout.height-end)
}
internal fun Modifier.firstPane(fold: Fold) = if (fold.vertical) fillMaxHeight().width(fold.start) else fillMaxWidth().height(fold.start)
internal fun Modifier.secondPane(fold: Fold?) = when {
    fold == null -> fillMaxSize()
    fold.vertical -> padding(start = fold.end).fillMaxSize()
    else -> padding(top = fold.end).fillMaxSize()
}
internal val LocalFold = compositionLocalOf<Fold?> { null }

@Composable internal fun rememberFoldOptics(tv: Boolean): FoldOpticsState {
    if (tv) return FoldOpticsState()
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
    } ?: return FoldOpticsState()
    val density = LocalDensity.current
    val flow = remember(activity, density) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map { info ->
            val f = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
            if (f == null) FoldOpticsState() else with(density) {
                val vertical = f.orientation == FoldingFeature.Orientation.VERTICAL
                val half = f.state == FoldingFeature.State.HALF_OPENED
                val posture = when {
                    !half -> FoldPosture.Flat
                    vertical -> FoldPosture.HalfOpenedBook
                    else -> FoldPosture.HalfOpenedTabletop
                }
                val b = f.bounds
                FoldOpticsState(
                    present = true,
                    posture = posture,
                    vertical = vertical,
                    creaseStartDp = if (vertical) b.left.toDp() else b.top.toDp(),
                    creaseEndDp = if (vertical) b.right.toDp() else b.bottom.toDp()
                )
            }
        }.catch { emit(FoldOpticsState()) }
    }
    return flow.collectAsStateWithLifecycle(FoldOpticsState()).value
}

@Composable internal fun rememberFold(activity: Activity): Fold? {
    val root = LocalLayout.current
    val density = LocalDensity.current
    val positions = remember(activity,density) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map { info ->
            val f = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
                it.isSeparating || it.state == FoldingFeature.State.HALF_OPENED || it.occlusionType == FoldingFeature.OcclusionType.FULL
            }
            if (f == null) null else with(density) {
                val b = f.bounds
                val half = f.state == FoldingFeature.State.HALF_OPENED
                if (f.orientation == FoldingFeature.Orientation.VERTICAL) Fold(true,b.left.toDp(),b.right.toDp(),half)
                else Fold(false,b.top.toDp(),b.bottom.toDp(),half)
            }
        }.catch { emit(null) }
    }
    val current by positions.collectAsStateWithLifecycle(null)
    return current?.takeIf { !root.tv && it.valid(root.width,root.height) }
}

@Composable internal fun WindowStage(model: CinemaModel, fold: Fold?, content: @Composable () -> Unit) {
    val full = LocalLayout.current
    val split = fold?.takeIf { !model.showing(Screen.Player) && model.ready }
    val pane = split?.area(full) ?: full
    val reduced = full.reduce
    val motion = tween<androidx.compose.ui.unit.Dp>(
        if (reduced) 0 else 240,
        easing = if (split != null) pageEase else returnEase
    )
    val shiftStart by animateDpAsState(split?.takeIf { it.vertical }?.end ?: 0.dp, motion, label = "分栏起点")
    val shiftTop by animateDpAsState(split?.takeIf { !it.vertical }?.end ?: 0.dp, motion, label = "分栏顶距")
    CompositionLocalProvider(LocalFold provides fold) {
        Box(Modifier.fillMaxSize()) {
            Crossfade(
                targetState = split,
                animationSpec = tween(if (reduced) 0 else 240, easing = pageEase),
                label = "分栏"
            ) { current ->
                if (current != null) CompanionPane(model, current)
            }
            Box(Modifier.fillMaxSize().padding(start = shiftStart, top = shiftTop).testTag("window-pane").consumeWindowInsets(when {
                split == null -> WindowInsets(0)
                split.vertical -> WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
                else -> WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
            })) {
                CompositionLocalProvider(LocalLayout provides pane,content = content)
            }
        }
    }
}

@Composable private fun CompanionPane(model: CinemaModel,fold: Fold) {
    val revision by model.store.revision.collectAsState()
    val preview = model.detail?.film?.takeIf { model.showing(Screen.Detail) }
    val recent = remember(revision,preview) {
        if (model.store.flag("private")) null else model.store.bookmarked("history").firstOrNull {
            it.identity != preview?.identity && it.site != "local" && !it.site.startsWith("ephemeral:")
        }
    }
    val film = preview ?: recent
    Box(Modifier.firstPane(fold).testTag("fold-companion").background(ink)) {
        Backdrop("screening",Modifier.matchParentSize())
        if (film != null && (film.picture.isNotBlank() || film.wide.isNotBlank())) Artwork(film,true,Modifier.matchParentSize(),edge = true)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(ink.copy(.73f),ink.copy(.22f),ink.copy(.97f)))))
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CinemaMark(Modifier.size(24.dp))
                Text("流光影院",color = pearl,style = typography.titleMedium)
            }
            Spacer(Modifier.weight(1f))
            Text(film?.name ?: "我的放映室",color = pearl,style = typography.headlineSmall,
                fontWeight = FontWeight.Bold,maxLines = 2,overflow = TextOverflow.Ellipsis)
            val meta = film?.subtitle.orEmpty()
            if (meta.isNotBlank()) Text(meta,color = pearl.copy(.86f),maxLines = 2,style = typography.bodyMedium,overflow = TextOverflow.Ellipsis)
            if (preview == null && recent != null) CinemaButton("继续观看",Icons.Outlined.PlayArrow) { model.open(recent,playNow = true) }
            else if (preview == null) CinemaButton("打开媒体",Icons.Outlined.FolderOpen) { model.go(Screen.Local) }
        }
    }
}
