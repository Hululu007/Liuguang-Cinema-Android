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
        val gap = if (layout.width < 960.dp) 14.dp else 19.dp
        val height = (maxHeight - 22.dp).coerceAtLeast(58.dp)
        val px = LocalDensity.current
        val visible = maxWidth - edge*2
        val ideal = (height*1.76f).coerceIn(133.dp,layout.width*.39f)
        val count = ((visible+gap)/(ideal+gap)).roundToInt().coerceIn(2,7)
        val width = with(px) { ((visible.roundToPx()-(count-1)*gap.roundToPx())/count).toDp() }
        val glow = 9.dp
        val step = with(px) { width.roundToPx() + gap.roundToPx() }
        val jump by remember(row,selected) { derivedStateOf { kotlin.math.abs(row.firstVisibleItemIndex-selected)>7 } }
        val at by animateFloatAsState(selected.toFloat(), if(layout.reduce || jump)
            snap() else tween(164,easing=glide),label="遥控器选框")
        TvCellRow(glow) {
            LazyRow(state=row,modifier=Modifier.padding(horizontal=edge-glow).fillMaxSize(),contentPadding=PaddingValues(horizontal=glow,vertical=11.dp),
                horizontalArrangement=Arrangement.spacedBy(gap)) {
                itemsIndexed(films,key={ _,movie -> movie.identity }) { index, movie ->
                    val resume = remember(revision,movie.identity) { model.store.resume(movie) }
                    val anchor = selected==index
                    val on = reading && anchor
                    val rise by animateFloatAsState(if(on) 1.04f else 1f,tween(if(layout.reduce) 0 else 166,easing=glide),label="海报聚焦")
                    Box(Modifier.size(width,height).then(if(anchor) Modifier.focusRequester(request) else Modifier)
                        .onFocusChanged { if(it.isFocused) choose(index) }
                        .graphicsLayer { scaleX=rise; scaleY=rise }
                        .clip(controlRadius).semantics { this.selected = anchor }
                        .onPreviewKeyEvent {
                            when(it.nativeKeyEvent.keyCode) {
                                NativeKey.KEYCODE_MEDIA_PLAY,NativeKey.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                    if(it.type==KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount==0) open(movie,true)
                                    true
                                }
                                else -> false
                            }
                        }.clickable(role=Role.Button,onClickLabel="打开详情") { choose(index); open(movie,false) }) {
                        Artwork(movie,true,Modifier.fillMaxSize(),edge=true,alignment=BiasAlignment(0f,-.39f))
                        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to Color.Transparent,
                            .49f to ink.copy(.04f),1f to ink.copy(.9f))))
                        Text(movie.name,Modifier.align(Alignment.BottomStart).padding(horizontal=13.dp,vertical=11.dp),
                            color=pearl,style=typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                        if(resume.progress>0f && !resume.finished) LinearProgressIndicator({resume.progress},
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(5.dp),color=day.lightTrack)
                    }
                }
            }
        }
        if(reading) {
            Box(Modifier.offset(edge,11.dp).size(width,height).graphicsLayer {
                // Scroll offsets track every frame. Only movement between cards is interpolated.
                translationX=(at-row.firstVisibleItemIndex)*step-row.firstVisibleItemScrollOffset
                scaleX=1.04f; scaleY=1.04f
            }.border(5.dp,day.lightTrack.copy(.62f),controlRadius).border(2.5.dp,pearl,controlRadius))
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
