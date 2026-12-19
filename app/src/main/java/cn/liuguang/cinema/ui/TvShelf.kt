package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.delay
import android.view.KeyEvent as NativeKey
import kotlin.math.roundToInt

/** A TV shelf owns one moving border, even while the list is scrolling underneath it. */
@Composable internal fun TvShelf(model: CinemaModel, films: List<Film>, selected: Int, row: LazyListState,
                                request: FocusRequester, modifier: Modifier, choose:(Int)->Unit, open:(Film,Boolean)->Unit) {
    val layout = LocalLayout.current
    val day = LocalDaylight.current
    val revision by model.store.revision.collectAsState()
    var reading by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier.onFocusChanged { reading = it.hasFocus }.focusGroup().testTag("vod-list")) {
        val edge = layout.safeTv
        val gap = if (layout.width < 960.dp) 15.dp else 20.dp
        val glow = 14.dp
        val height = (maxHeight - glow * 2).coerceAtLeast(58.dp)
        val px = LocalDensity.current
        val visible = maxWidth - edge * 2
        val ideal = (height * 1.76f).coerceIn(133.dp, layout.width * .39f)
        val count = ((visible + gap) / (ideal + gap)).roundToInt().coerceIn(2, 7)
        val width = with(px) { ((visible.roundToPx() - (count - 1) * gap.roundToPx()) / count).toDp() }
        val step = with(px) { width.roundToPx() + gap.roundToPx() }
        val jump by remember(row, selected) { derivedStateOf { kotlin.math.abs(row.firstVisibleItemIndex - selected) > 7 } }
        val at by animateFloatAsState(
            selected.toFloat(),
            if (layout.reduce || jump) snap() else spring(dampingRatio = 0.80f, stiffness = 430f),
            label = "遥控器选框"
        )
        TvCellRow(glow) {
            LazyRow(state = row, modifier = Modifier.padding(horizontal = edge - glow).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = glow, vertical = glow),
                horizontalArrangement = Arrangement.spacedBy(gap)) {
                itemsIndexed(films, key = { _, movie -> movie.identity }) { index, movie ->
                    val resume = remember(revision, movie.identity) { model.store.resume(movie) }
                    val anchor = selected == index
                    val on = reading && anchor
                    val rise by animateFloatAsState(
                        if (on) 1.045f else 1f,
                        if (layout.reduce) snap() else spring(dampingRatio = 0.78f, stiffness = 430f),
                        label = "海报聚焦"
                    )
                    Box(Modifier.size(width, height).zIndex(if (on) 2f else 0f)
                        .then(if (anchor) Modifier.focusRequester(request) else Modifier)
                        .onFocusChanged { if (it.isFocused) choose(index) }
                        .graphicsLayer { scaleX = rise; scaleY = rise }
                        .clip(controlRadius).semantics { this.selected = anchor }
                        .onPreviewKeyEvent {
                            when (it.nativeKeyEvent.keyCode) {
                                NativeKey.KEYCODE_MEDIA_PLAY, NativeKey.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                    if (it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount == 0 &&
                                        movie.target(model.selected)==CatalogTarget.Video) open(movie, true)
                                    true
                                }
                                else -> false
                            }
                        }.clickable(role = Role.Button, onClickLabel = movie.target(model.selected).let {
                            if (it==CatalogTarget.Video) "打开详情" else it.label
                        }) { choose(index); open(movie, false) }) {
                        Artwork(movie, true, Modifier.fillMaxSize(), edge = true, alignment = BiasAlignment(0f, -.39f))
                        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to Color.Transparent,
                            .46f to ink.copy(.06f), 1f to ink.copy(if (on) .92f else .86f))))
                        if (movie.remark.isNotBlank()) {
                            Text(
                                movie.remark,
                                Modifier.align(Alignment.TopEnd).padding(8.dp)
                                    .clip(RoundedCornerShape(8.dp)).background(ink.copy(.68f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                color = pearl.copy(.95f),
                                style = typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(movie.name, Modifier.align(Alignment.BottomStart).padding(horizontal = 13.dp, vertical = 11.dp),
                            color = pearl, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                            style = typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (resume.progress > 0f && !resume.finished) LinearProgressIndicator({ resume.progress },
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(5.dp), color = day.lightTrack)
                    }
                }
            }
        }
        if (reading) {
            val frameRadius = RoundedCornerShape(16.dp)
            Box(Modifier.offset(edge, glow).size(width, height).graphicsLayer {
                // Scroll offsets track every frame. Only movement between cards is interpolated.
                translationX = (at - row.firstVisibleItemIndex) * step - row.firstVisibleItemScrollOffset
                scaleX = 1.045f; scaleY = 1.045f
            }
                .border(6.dp, day.lightTrack.copy(.42f), frameRadius)
                .border(3.5.dp, ink.copy(.72f), controlRadius)
                .border(2.5.dp, pearl, controlRadius))
        }
        LaunchedEffect(selected,reading,films.size,model.page.more,model.page.loading) {
            if(reading && selected >= films.size-3 && model.page.more && !model.page.loading &&
                model.page.problem.isEmpty() && films === model.page.current.films) {
                delay(185)
                model.load(more=true)
            }
        }
    }
}
