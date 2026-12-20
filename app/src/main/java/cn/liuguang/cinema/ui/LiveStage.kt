package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import coil3.compose.SubcomposeAsyncImage

@Composable internal fun WideLiveWelcome(model: CinemaModel, now: Long, add: () -> Unit, open: () -> Unit) {
    val layout = LocalLayout.current
    val tall = layout.height > 575.dp
    FeedColumn(Modifier.fillMaxSize(),inside=Modifier.padding(bottom=20.dp),enabled=model.screen == Screen.Live,
        verticalArrangement=Arrangement.spacedBy(18.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = if(tall) 328.dp else 225.dp).clip(largeRadius).background(ink)) {
            val backdrop = rememberPageLayer(true)
            Backdrop("television",Modifier.matchParentSize().pageLayer(backdrop),Alignment.CenterEnd)
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                0f to ink.copy(.94f),.46f to ink.copy(.69f),.94f to Color.Transparent)))
            Column(Modifier.align(Alignment.CenterStart).padding(if(tall) 32.dp else 22.dp),
                verticalArrangement=Arrangement.spacedBy(13.dp)) {
                BroadcastDate(now,backdrop)
                Text("把喜欢的频道带到这里",color=pearl,style=typography.headlineLarge,maxLines=2)
                Text("M3U  ·  TXT  ·  JSON  ·  XMLTV",color=pearl.copy(.84f),style=typography.bodyLarge)
                FlowRow(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    CinemaButton("订阅直播链接",Icons.Outlined.AddLink,action=add)
                    CinemaButton("本地列表",Icons.Outlined.FolderOpen,active=false,action=open)
                }
            }
        }
        Entry("从仓库读取","添加包含直播频道的仓库",Icons.Outlined.Layers) { model.go(Screen.Sources) }
    }
}

@Composable internal fun StationTile(channel: Channel,number: Int,show: Programme?,now: Long,active: Boolean,
    marked: Boolean, preview: (() -> Unit)?,select: () -> Unit, play: () -> Unit,favorite: () -> Unit) {
    val sky = LocalDaylight.current
    val accent = if(active) sky.link else palette.onSurfaceVariant
    val layout = LocalLayout.current
    val station = if (preview != null) Modifier.onFocusChanged { if (it.isFocused) preview() }
        .onPreviewKeyEvent {
            if (it.nativeKeyEvent.keyCode != android.view.KeyEvent.KEYCODE_MEDIA_PLAY) false
            else {
                if(it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount == 0) play()
                true
            }
        } else Modifier
    val current = show != null && now in show.start until show.end
    val focused = if(active) palette.secondary.copy(.13f) else palette.surface.copy(.58f)
    Row(Modifier.fillMaxWidth().glass(radius,Optic.Control,focused),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(station).testTag("station-$number").focusRing().clip(radius)
            .semantics { selected = active }
            .clickable(role=Role.Button,onClickLabel=if(preview != null && (current || show == null)) "播放频道" else "查看节目单",onClick=select)
            .heightIn(min=68.dp).padding(horizontal=10.dp,vertical=8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
            val badge: @Composable () -> Unit = {
                Text(number.toString().padStart(2,'0'),style=typography.titleSmall,color=accent,
                    fontFamily=LocalFonts.current.family("time"),maxLines=1)
            }
            Box(Modifier.size(44.dp).stationGlass(channel.logo.web(),accent),contentAlignment=Alignment.Center) {
                if (channel.logo.web()) SubcomposeAsyncImage(artworkModel(channel.logo,channel.fromPeer),null,
                    Modifier.fillMaxSize().padding(4.dp),contentScale=ContentScale.Fit,
                    error={ Box(Modifier.fillMaxSize().background(palette.surface,radius),contentAlignment=Alignment.Center) { badge() } })
                else badge()
            }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(channel.name,style=typography.titleMedium,fontWeight=FontWeight.Bold,
                    maxLines=1,overflow=TextOverflow.Ellipsis)
                val caption = when {
                    show == null -> "${channel.group}  ·  ${channel.urls.size} 条线路"
                    current -> show.title
                    else -> show.start.broadcastTime()+"  "+show.title
                }
                Text(caption,style=typography.bodySmall,color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                if (current) {
                    val progress = ((now-show.start).toFloat()/(show.end-show.start).coerceAtLeast(1)).coerceIn(0f,1f)
                    Box(Modifier.fillMaxWidth().height(3.dp).background(palette.outlineVariant,CircleShape)) {
                        Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(sky.indicator,CircleShape))
                    }
                }
            }
        }
        if (!layout.tv || preview == null)
            Tool(Icons.Outlined.PlayCircle,"播放"+channel.name,play)
        IconButton(favorite,Modifier.size(48.dp).focusRing(CircleShape)) {
            Icon(if (marked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                if (marked) "取消收藏" else "收藏频道",tint=if(marked) sky.mark else palette.onSurfaceVariant)
        }
    }
}

/** With limited vertical room, the source name also opens source management. */
@Composable internal fun CompactStationBar(name: String,select: () -> Unit,find: () -> Unit,refresh: () -> Unit,add: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(palette.background).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
        .padding(horizontal=8.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min=48.dp).focusRing(radius,Optic.Control).clip(radius)
            .clickable(role=Role.Button,onClickLabel="切换直播源",onClick=select).padding(horizontal=6.dp),
            horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
            if (LocalLayout.current.width >= 320.dp) Icon(Icons.Outlined.LiveTv,null,Modifier.size(21.dp),tint=LocalDaylight.current.mark)
            Text(name,Modifier.weight(1f,false),style=typography.titleMedium,color=palette.onSurface,maxLines=1,overflow=TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ExpandMore,"切换直播源",Modifier.size(18.dp),tint=palette.onSurface)
        }
        LensButton(Icons.Outlined.Search,"搜索频道",onCanvas=true,action=find)
        LensButton(Icons.Outlined.Refresh,"刷新频道",onCanvas=true,action=refresh)
        if(LocalLayout.current.width >= 350.dp) LensButton(Icons.Outlined.Add,"添加直播源",onCanvas=true,action=add)
    }
}
