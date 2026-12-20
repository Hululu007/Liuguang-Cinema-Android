package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VerticalAlignTop
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Keep cursors within a single open directory. A page that only contains
 * duplicates or hidden files may still advance to useful rows on the next swipe. */
internal class FeedCursor {
    private val used = mutableSetOf<String>()

    fun advance(requested: String, offered: String): String {
        if (requested.isBlank()) used.clear() else used.add(requested)
        return offered.takeUnless { it.isBlank() || it in used }.orEmpty()
    }
}

/** An empty filtered batch still needs a focus target for a TV remote. */
@Composable internal fun FeedContinuation(message: String, feed: FeedScroll, modifier: Modifier = Modifier) {
    val tv = LocalLayout.current.tv
    val remote = if (!tv) Modifier else Modifier.focusRequester(feed.hint)
        .onFocusChanged { feed.hintFocused = it.isFocused }
        .onPreviewKeyEvent {
            // The viewport already observed Down. Keep the same key from
            // moving to a filter button or activating a card underneath it.
            it.key.isConfirm() || it.key == Key.DirectionDown && feed.paging &&
                feed.range().ready(gesture=true,fill=false,minimumItems=0)
        }.focusRing(stationary=true).focusable()
    Text(message + if (tv) "，按下方向键继续浏览" else "，向上滑动继续浏览",
        modifier.fillMaxWidth().then(remote).padding(12.dp),
        style=typography.bodyMedium)
}

internal data class FeedRange(
    val total: Int, val last: Int, val visible: Int, val backward: Boolean, val forward: Boolean
) {
    fun ready(gesture: Boolean, fill: Boolean, minimumItems: Int): Boolean {
        if (last < 0 || total < minimumItems || visible == 0) return false
        // A tall first card may still be clipped while it is the final
        // selectable item. A DPAD remote then has nowhere else to scroll to.
        if (last == total - 1) return gesture || fill && !forward && !backward
        return gesture && backward && total - 1 - last <= (visible / 2).coerceIn(2,12)
    }
}

/** Observe intent separately from layout. A restored offset, focus search, a
 * resized keyboard or a page delivered after reconnect is not a new swipe. */
internal class FeedScroll(
    val range: () -> FeedRange, val top: suspend (Boolean) -> Unit, horizontal: Boolean,
    val moving: () -> Boolean = { false }
) {
    val anchor = FocusRequester()
    val hint = FocusRequester()
    var hintFocused = false
    var focused by mutableStateOf(false)
    var forward by mutableStateOf(false)
    var paging = false
    val focus = Modifier.focusRequester(anchor).onFocusChanged { focused = it.hasFocus }.focusGroup()
    val input = focus
        .onPreviewKeyEvent { event ->
            if (paging && event.type == KeyEventType.KeyDown) {
                when (event.key) {
                    if (horizontal) Key.DirectionRight else Key.DirectionDown -> forward = true
                    if (horizontal) Key.DirectionLeft else Key.DirectionUp -> forward = false
                }
            }
            false
        }
        .pointerInput(this) {
            awaitEachGesture {
                val start = awaitFirstDown(requireUnconsumed = false,pass = PointerEventPass.Initial)
                // A short first page cannot scroll, but a swipe still requests
                // the next page. Leave taps, nested carousels and refresh alone.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (!change.pressed || change.id != start.id) break
                    val delta = change.position - start.position
                    if (delta.getDistance() <= viewConfiguration.touchSlop) continue
                    val along = if (horizontal) delta.x else delta.y
                    val cross = if (horizontal) delta.y else delta.x
                    forward = paging && -along > abs(cross)
                    // A list shorter than its viewport doesn't consume the drag.
                    // Cancel the underlying tap so a swipe cannot open a card.
                    if (-along > abs(cross) && range().let { !it.backward && !it.forward }) change.consume()
                    break
                }
            }
        }
}

/** Keep the last row reachable when the floating control is visible, without
 * making an otherwise short viewport scroll just to show that control. */
@Composable internal fun FeedScroll.bottomInset(minimum: Dp, bottom: Dp = 12.dp): Dp {
    val away by remember(this) { derivedStateOf { range().backward } }
    return if (away && !LocalLayout.current.tv) maxOf(minimum,bottom + 56.dp) else minimum
}

@Composable internal fun FeedList(
    modifier: Modifier = Modifier, state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp), verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    viewport: Modifier = Modifier, enabled: Boolean = true, bottom: Dp = 12.dp, tvBack: Boolean = true,
    television: Boolean = LocalLayout.current.tv, topInHeader: Boolean = false,
    content: LazyListScope.() -> Unit
) {
    val feed = rememberFeed(state)
    val direction = LocalLayoutDirection.current
    val away by remember(state) { derivedStateOf { state.canScrollBackward } }
    // Allow a trailing action on the last item to clear the floating button.
    // A short list with no scroll range must not gain one from this padding.
    val inset = if (television || topInHeader || !enabled || !away) contentPadding else PaddingValues(
        start=contentPadding.calculateStartPadding(direction),end=contentPadding.calculateEndPadding(direction),
        top=contentPadding.calculateTopPadding(),bottom=maxOf(contentPadding.calculateBottomPadding(),bottom+56.dp))
    Box(modifier) {
        LazyColumn(Modifier.fillMaxWidth().then(viewport).then(if (tvBack && television) feed.focus else Modifier),state,inset,
            verticalArrangement = verticalArrangement,content = content)
        if (!topInHeader || television) FeedNavigation(feed,enabled=enabled,bottom=bottom,tvBack=tvBack,television=television)
    }
}

@Composable internal fun FeedColumn(
    modifier: Modifier, state: ScrollState = rememberScrollState(), inside: Modifier = Modifier, viewport: Modifier = Modifier,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top, enabled: Boolean = true, tvBack: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val feed = remember(state) {
        FeedScroll({ FeedRange(1,0,1,state.canScrollBackward,state.canScrollForward) },
            { animate -> if (animate) state.animateScrollTo(0) else state.scrollTo(0) },false)
    }
    Box(modifier) {
        Column(Modifier.fillMaxWidth().then(viewport).then(if (tvBack && LocalLayout.current.tv) feed.focus else Modifier)
            .verticalScroll(state).then(inside),
            verticalArrangement=verticalArrangement) {
            content()
            if (enabled && !LocalLayout.current.tv && state.canScrollBackward) Spacer(Modifier.height(60.dp))
        }
        FeedNavigation(feed,enabled=enabled,tvBack=tvBack)
    }
}

@Composable internal fun rememberFeed(state: LazyGridState): FeedScroll = remember(state) {
    FeedScroll({
        val layout = state.layoutInfo
        FeedRange(layout.totalItemsCount,layout.visibleItemsInfo.lastOrNull()?.index ?: -1,
            layout.visibleItemsInfo.size,state.canScrollBackward,state.canScrollForward)
    },{ animate -> if (animate) state.animateScrollToItem(0) else state.scrollToItem(0) },false) { state.isScrollInProgress }
}

@Composable internal fun rememberFeed(state: LazyListState, horizontal: Boolean = false): FeedScroll = remember(state,horizontal) {
    FeedScroll({
        val layout = state.layoutInfo
        FeedRange(layout.totalItemsCount,layout.visibleItemsInfo.lastOrNull()?.index ?: -1,
            layout.visibleItemsInfo.size,state.canScrollBackward,state.canScrollForward)
    },{ animate -> if (animate) state.animateScrollToItem(0) else state.scrollToItem(0) },horizontal) { state.isScrollInProgress }
}

/** One request per forward gesture and continuation. Call after the lazy view,
 * with feed.input on the viewport, and suppress while a child owns Back. */
@Composable internal fun BoxScope.FeedNavigation(
    feed: FeedScroll, next: Any? = null, loading: Boolean = false, enabled: Boolean = true,
    television: Boolean = LocalLayout.current.tv, bottom: Dp = 12.dp, onTop: (() -> Unit)? = null,
    fill: Boolean = false, minimumItems: Int = 0, tvBack: Boolean = true, load: () -> Unit = {}
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = enabled && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && LocalWindowInfo.current.isWindowFocused
    val latestLoad by rememberUpdatedState(load)
    val latestTop by rememberUpdatedState(onTop)
    val currentFeed by rememberUpdatedState(feed)
    val visible by rememberUpdatedState(active)
    val layout = LocalLayout.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val scrolled by remember(feed) { derivedStateOf { feed.range().backward } }
    var replacing by remember(feed,active,television) { mutableStateOf<Any?>(null) }
    var held by remember(feed,replacing) { mutableStateOf(false) }
    val canPage = active && next != null && !loading && replacing == null
    SideEffect { feed.paging = canPage }
    LaunchedEffect(feed) {
        // Bound an unused gesture to the current scroll, including its fling.
        // A later programmatic reveal must never spend an old key or touch.
        snapshotFlow { feed.forward }.collectLatest { armed ->
            if (armed) {
                delay(350)
                snapshotFlow { feed.moving() }.first { !it }
                withFrameNanos { }
                feed.forward = false
            }
        }
    }
    // The focus handoff can be canceled before loading ever changes. In
    // that case the same cursor must listen again for a fresh gesture.
    LaunchedEffect(feed,canPage,next,television,fill,minimumItems) {
        feed.forward = false
        if (!canPage) return@LaunchedEffect
        fun nearEnd() = feed.range().ready(feed.forward,fill,minimumItems)
        while (true) {
            snapshotFlow { nearEnd() }.first { it }
            // Don't mistake the old footer for the last row of a cached page.
            withFrameNanos { }
            if (nearEnd()) {
                feed.forward = false
                if (television && feed.hintFocused) replacing = next else latestLoad()
                break
            }
        }
    }
    // An empty page is often replaced by a non-focusable progress bar. Hold
    // focus on the viewport until its next hint, retry button or card exists.
    // Leaving the viewport (or the window) must cancel the return of focus.
    if (replacing != null) {
        val viewport = remember { FocusRequester() }
        val busy by rememberUpdatedState(loading)
        val cursor by rememberUpdatedState(next)
        Box(Modifier.matchParentSize().padding(3.dp).focusRequester(viewport)
            .onFocusChanged { held = it.isFocused }
            .onPreviewKeyEvent { it.key.isConfirm() || it.key == Key.DirectionDown }
            .semantics { stateDescription = "正在读取" }
            .focusRing(stationary=true).focusable())
        LaunchedEffect(feed,replacing) {
            try {
                if (!feed.hintFocused || busy || cursor != replacing) return@LaunchedEffect
                val acquired = viewport.requestFocus()
                latestLoad()
                if (!acquired) return@LaunchedEffect
                // Some screens first update a page number then start their
                // request from a launched effect in the following composition.
                repeat(2) { withFrameNanos { } }
                snapshotFlow { !busy || !held }.first { it }
                withFrameNanos { }
                if (held && visible && currentFeed === feed) {
                    if (!runCatching { feed.hint.requestFocus() }.getOrDefault(false) &&
                        !runCatching { feed.anchor.requestFocus() }.getOrDefault(false))
                        focus.moveFocus(FocusDirection.Up)
                }
            } finally { replacing = null }
        }
    }
    fun toTop() {
        feed.forward = false
        val restore = television && (feed.focused || held)
        replacing = null
        if (restore) focus.clearFocus(force = true)
        scope.launch {
            feed.top(!television && !layout.reduce)
            withFrameNanos { }
            if (visible && currentFeed === feed) {
                val callback = latestTop
                if (callback != null) callback()
                else if (restore && !runCatching { feed.anchor.requestFocus() }.getOrDefault(false))
                    focus.moveFocus(FocusDirection.Next)
            }
        }
    }
    val keyboard = television && WindowInsets.ime.getBottom(LocalDensity.current) > 0
    BackHandler(active && television && tvBack && !keyboard && scrolled && (feed.focused || held || onTop != null)) { toTop() }
    if (active && !television && scrolled) {
        FeedTopButton(Modifier.align(Alignment.BottomEnd).padding(end=14.dp,bottom=bottom), ::toTop)
    }
}

@Composable internal fun FeedTopButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    FilledTonalIconButton(onClick,modifier.size(48.dp).testTag("feed-top")) {
        Icon(Icons.Outlined.VerticalAlignTop,"回到顶部")
    }
}
