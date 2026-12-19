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

/** A single backdrop behind the title and the shelf. Only a settled focus decodes large art. */
@Composable internal fun TvBackdrop(movie: Film?, fallback: String, modifier: Modifier = Modifier) {
    val day = LocalDaylight.current
    val layout = LocalLayout.current
    val dark = lerp(ink,day.skyTop,if(day.light) .62f else .28f)
    var still by remember { mutableStateOf(movie) }
    LaunchedEffect(movie?.identity,movie?.wide,movie?.picture) {
        if (still != null && !layout.reduce) delay(105)
        still = movie
    }
    Box(modifier.background(dark)) {
        Crossfade(still,Modifier.fillMaxSize(),tween(if(layout.reduce) 0 else 280,easing=glide),label="影院封面") { film ->
            Box(Modifier.fillMaxSize(),contentAlignment = Alignment.TopEnd) {
                if (film==null) Backdrop(fallback,Modifier.fillMaxSize(),Alignment.CenterEnd)
                else Artwork(film,true,Modifier.fillMaxWidth(.805f).fillMaxHeight(.9f),edge=true,
                    alignment = BiasAlignment(0f,-.42f))
            }
        }
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            0f to dark,.20f to dark,.38f to dark.copy(.79f),.63f to dark.copy(.13f),1f to Color.Transparent)))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to ink.copy(.80f),.21f to ink.copy(.18f),.37f to Color.Transparent,
            .62f to dark.copy(.36f),.84f to dark,1f to dark)))
    }
}

@Composable internal fun TvBillboard(film: Film, target: CatalogTarget, saved: Resume, focus: TvFocus, modifier: Modifier,
                                     play: () -> Unit, details: () -> Unit) {
    val layout = LocalLayout.current
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.testTag("vod-featured")) {
        val tall = maxHeight >= 280.dp * scale
        val mid = maxHeight >= 203.dp * scale
        val narrow = maxWidth < 780.dp
        val title = when {
            tall -> typography.displayLarge
            mid -> typography.displayMedium
            else -> typography.headlineLarge
        }
        val resume = !saved.finished && saved.position > 0
        Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(if(narrow) .75f else .58f),
            verticalArrangement=Arrangement.spacedBy(if(tall) 12.dp else 7.dp)) {
            if(mid) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                ScoreLabel(film.score,true)
                if(film.subtitle.isNotEmpty()) Text(film.subtitle,style = typography.bodyLarge,color=pearl.copy(.92f),
                    maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            Text(film.name,style=title.copy(shadow=Shadow(ink.copy(.74f),Offset(1f,3f),9f)),
                fontWeight=FontWeight.Bold,color=pearl,fontFamily=LocalFonts.current.family("poster"),
                maxLines=1,overflow=TextOverflow.Ellipsis)
            if(mid) {
                val copy = film.description.ifBlank { film.actor }
                if (copy.isNotBlank()) Text(copy,Modifier.fillMaxWidth(.88f),style=typography.bodyLarge,color=pearl.copy(.82f),
                    maxLines=if (tall) 2 else 1,overflow=TextOverflow.Ellipsis)
                if (tall) Spacer(Modifier.height(1.dp))
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(13.dp)) {
                val primary = Modifier.focusRequester(focus.primary).focusProperties { up=focus.tab }
                if (target == CatalogTarget.Video) {
                    TvCommand(if(resume) "继续观看" else "立即播放",Icons.Outlined.PlayArrow,primary,true,play)
                    TvCommand("详情",Icons.Outlined.Info,Modifier.focusProperties { up=focus.tab; down=focus.categories },action=details)
                    if(resume && !narrow) Text("上次看到 "+formatTime(saved.position),color=pearl.copy(.8f),style=typography.bodyMedium)
                } else {
                    val icon = when (target) {
                        CatalogTarget.Action -> Icons.Outlined.Tune
                        CatalogTarget.Folder -> Icons.Outlined.Folder
                        CatalogTarget.Wallpaper -> Icons.Outlined.Photo
                        else -> Icons.Outlined.Info
                    }
                    TvCommand(target.label,icon,primary,true,details)
                }
            }
        }
    }
}

@Composable internal fun TvWelcome(model: CinemaModel, live: Boolean, modifier:Modifier) {
    val state = rememberScrollState()
    Column(modifier.testTag(if(live) "vod-live-only" else "vod-empty").verticalScroll(state),
        verticalArrangement=Arrangement.spacedBy(16.dp,Alignment.CenterVertically)) {
        Text(if(live) "已导入直播源" else "你的私人影院",style=typography.displayMedium,
            fontWeight=FontWeight.Bold,color=pearl)
        Text(if(live) "打开直播看节目，也可以另加点播片源" else "用手机扫码即可秒推仓库与影片链接，也可以手动添加或连接电脑同步。",
            style=typography.titleMedium,color=pearl.copy(.88f))
        FlowRow(Modifier.padding(6.dp),horizontalArrangement=Arrangement.spacedBy(14.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(live) TvCommand("前往直播",Icons.Outlined.LiveTv,primary=true) { model.go(Screen.Live) }
            TvCommand("扫码推送",Icons.Outlined.QrCode2,primary=!live) { model.promptTvPush = true }
            TvCommand(if(live) "添加点播" else "导入片源",Icons.Outlined.Add) { model.go(Screen.Sources) }
            TvCommand("连接电脑",Icons.Outlined.Computer) { model.go(Screen.Link) }
            TvCommand("本地播放",Icons.Outlined.FolderOpen) { model.go(Screen.Local) }
        }
    }
}
