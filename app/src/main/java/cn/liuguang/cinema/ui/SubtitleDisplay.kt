package cn.liuguang.cinema.ui

import android.graphics.Typeface
import android.util.TypedValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class SubtitleLook(
    val size: Float=19f, val foreground: Float=1f, val background: Float=.66f,
    val bottom: Float=.08f, val tone:Int=0, val bold:Boolean=false, val unify:Boolean=false
) {
    val text get()=colors[tone].copy(alpha=foreground)
    val fill get()=Color.Black.copy(alpha=background)
    fun points(compact:Boolean,pip:Boolean) = TextSizes.subtitle(size.toString(),compact,pip)
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun applyEmbedded(view:SubtitleView,compact:Boolean,pip:Boolean,tvControls:Boolean,font:Typeface) {
        view.setApplyEmbeddedStyles(!unify)
        view.setApplyEmbeddedFontSizes(!unify)
        view.setBottomPaddingFraction(if (tvControls) maxOf(bottom,.43f) else bottom)
        view.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP,points(compact,pip))
        view.setStyle(CaptionStyleCompat(text.toArgb(),fill.toArgb(),0,CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            android.graphics.Color.BLACK,if (bold) Typeface.create(font,Typeface.BOLD) else font))
    }
    companion object {
        val colors=listOf(Color.White,Color(0xffffe685),Color(0xffa5ebff),Color(0xffb6f6bc))
        fun read(store:Vault)=SubtitleLook(TextSizes.subtitle(store.string("subSize")),
            TextSizes.read(store.string("subAlpha"),.25f..1f,1f),
            TextSizes.read(store.string("subBackground"),0f..1f,.66f),
            TextSizes.read(store.string("subPosition"),0f..0.4f,.08f),
            store.string("subTone").toIntOrNull()?.takeIf { it in colors.indices } ?: 0,
            store.flag("subBold"),store.flag("subtitlePlain"))
    }
}

@Composable internal fun LoadSubtitles(state:Overlay,item:Playback) {
    val key=item.captionKey
    DisposableEffect(state,key) {
        onDispose {
            if (state.model.activeCaptions?.key==key) state.clearExternal(false)
        }
    }
    LaunchedEffect(state,key,item.subtitle,item.driveSubtitles,item.film.localSubtitles) {
        state.clearExternal(false)
        state.sourceTracks=emptyList()
        if (item.audio) return@LaunchedEffect
        val tracks=withContext(Dispatchers.Default) { CaptionSources.provided(item) }
        state.sourceTracks=tracks
        val store=state.store
        var lastSaved:String?=null
        store.revision.map { store.string("subtitle."+item.historyKey) to store.flag("subtitleAuto",true) }
            .distinctUntilChanged().flowOn(Dispatchers.IO).collectLatest { (saved,enabled) ->
                val changed=lastSaved!=null && lastSaved!=saved
                lastSaved=saved
                if (state.manualSubtitle && !changed) return@collectLatest
                if (changed || !enabled && saved.isBlank()) state.clearExternal(false)
                val choices=when {
                    saved.isNotBlank() -> listOf(CaptionTrack("本集智能字幕",saved))
                    enabled -> tracks.take(2)
                    else -> emptyList()
                }
                for (track in choices) {
                    if (state.manualSubtitle) break
                    try {
                        state.chooseTrack(item,track,automatic=true)
                        if (changed && saved.isNotBlank()) state.showText=true
                        break
                    } catch (e:Exception) {
                        currentCoroutineContext().ensureActive()
                        if (e is CancellationException || state.manualSubtitle) break
                        if (track===choices.last()) state.subtitleStatus="字幕暂不可用，可切换轨道或手动导入"
                    }
                }
            }
    }
}

@Composable internal fun BoxScope.SubtitleLayer(state:Overlay,look:SubtitleLook,pip:Boolean,
                                               compact:Boolean,liveText:String,connected:Boolean) {
    val loaded=state.subtitle
    val playing=state.engine.playing
    val player=state.player
    val text=when {
        connected || liveText.isNotBlank() -> liveText
        loaded==null -> return
        else -> {
            val timing=state.draftTiming ?: state.timing
            val position=if (!playing) state.pos else null
            // Only a cue boundary invalidates the text node. Do not redraw the
            // controls on each clock sample or quantize subtitles to progress ticks.
            var line by remember(loaded) { mutableStateOf("") }
            LaunchedEffect(player,loaded,timing,playing,position) {
                do {
                    line=loaded.active(timing.stamp(player.currentPosition.coerceAtLeast(0L)))
                    if (playing) delay(40L)
                } while (isActive && playing)
            }
            line
        }
    }
    if (text.isBlank()) return
    val layout=LocalLayout.current
    val controls=state.controls && !pip
    val clearance=when {
        pip -> 2.dp
        compact -> if (controls) 48.dp else 6.dp
        controls && layout.tv && layout.rail -> if (layout.height>=510.dp) 220.dp else 171.dp
        controls -> 121.dp
        else -> 6.dp
    }
    BoxWithConstraints(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
        .then(if (pip) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing))) {
        val bottom=maxOf(clearance,maxHeight*look.bottom).coerceAtMost(maxHeight*.58f)
        Box(Modifier.align(Alignment.BottomCenter).padding(horizontal=if (pip) 3.dp else if (compact) 9.dp else 20.dp)
            .padding(bottom=bottom)) {
            StyledCaption(text,look,look.points(compact,pip),pip)
        }
    }
}

@Composable internal fun StyledCaption(text:String,look:SubtitleLook,points:Float,pip:Boolean=false) {
    Text(text,Modifier.testTag("subtitle-text").background(look.fill,controlRadius)
        .padding(horizontal=if (pip) 4.dp else 9.dp,vertical=if (pip) 1.dp else 3.dp),
        color=look.text,fontFamily=LocalFonts.current.family("subtitle"),
        fontWeight=if (look.bold) FontWeight.Bold else FontWeight.Medium,
        style=TextStyle(shadow=Shadow(Color.Black.copy(alpha=look.foreground),blurRadius=3f)),
        fontSize=points.sp,lineHeight=(points*1.24f).sp,maxLines=if (pip) 3 else 6,textAlign=TextAlign.Center)
}
