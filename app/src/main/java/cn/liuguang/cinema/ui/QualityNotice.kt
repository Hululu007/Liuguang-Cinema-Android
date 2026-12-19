package cn.liuguang.cinema.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.player.QualityFeedback
import kotlinx.coroutines.delay

/** A single short-lived layer. Never recreate the video surface or open
 * playback controls just to acknowledge a rendition change. */
@Composable internal fun BoxScope.QualityNotice(feedback: QualityFeedback, top: Boolean, hidden: Boolean) {
    val cue = feedback.notice ?: return
    val reduce = LocalLayout.current.reduce
    val progress = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(cue,hidden,reduce) {
        val age = SystemClock.elapsedRealtime() - cue.at
        if (hidden && age < 1500) delay(1500-age)
        if (!hidden && age < 1500) {
            if (reduce) progress.snapTo(1f) else progress.animateTo(1f,tween(145,easing=glide))
            delay(if (cue.failure) 1780 else 1040)
            if (!reduce) progress.animateTo(0f,tween(130))
        }
        feedback.clear(cue)
    }
    if (hidden || SystemClock.elapsedRealtime() - cue.at > 3500) return
    Row(Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing)
        .padding(top=if (top) 66.dp else 14.dp,end=16.dp).graphicsLayer {
            val v = progress.value
            alpha = v
            translationY = -5.dp.toPx()*(1f-v)
            scaleX = .975f+.025f*v
            scaleY = scaleX
        }.background(Color(0xD21B1D22),CircleShape).padding(horizontal=12.dp,vertical=7.dp)
        .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
        Box(Modifier.size(6.dp).background(if (cue.failure) Color(0xFFFFB378) else Color(0xFF96DEBD),CircleShape))
        Text(cue.label,style=typography.labelMedium,color=Color.White,maxLines=1)
    }
}
