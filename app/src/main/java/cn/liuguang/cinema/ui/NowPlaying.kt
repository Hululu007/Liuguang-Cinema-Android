@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

@Composable internal fun BoxScope.CompactControls(state: Overlay,item: Playback,activity: MainActivity, focus: FocusRequester) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val narrow = maxWidth < 352.dp || LocalDensity.current.fontScale > 1.26f
        val short = maxHeight < 166.dp
        val limited = maxWidth < 248.dp
        val folded = LocalFold.current != null
        Row(Modifier.fillMaxWidth().align(Alignment.TopCenter),verticalAlignment=Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { state.close() }
            Spacer(Modifier.weight(1f))
            Tool(Icons.Outlined.LockOpen,"锁定画面") { state.locked=true; state.touch() }
            if (!limited) {
                if (item.cast != null) Tool(Icons.Outlined.CastConnected,"管理投屏") { state.drawer = Drawer.Cast }
                else Tool(Icons.Outlined.Cast,"投屏") { state.drawer = Drawer.Cast }
                Tool(Icons.Outlined.PictureInPictureAlt,"画中画") { activity.pip() }
            }
            Tool(Icons.Outlined.MoreHoriz,"更多播放选项") { state.drawer=Drawer.More }
        }
        val canPlay = !state.engine.buffering && state.engine.failure.isBlank()
        if (canPlay && !short) Row(Modifier.align(Alignment.Center),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(if(limited) 6.dp else 15.dp)) {
            val stations = item.live && item.stations.size>1
            if (stations || state.engine.canAdvance(-1)) Tool(Icons.Outlined.SkipPrevious,if (stations) "上一频道" else "上一集") { state.tune(item,-1) }
            else Spacer(Modifier.size(48.dp))
            PlayButton(state,focus)
            if(stations || state.engine.canAdvance(1)) Tool(Icons.Outlined.SkipNext,if (stations) "下一频道" else "下一集") { state.tune(item,1) }
            else Spacer(Modifier.size(48.dp))
        }
        Row(Modifier.fillMaxWidth().align(Alignment.BottomCenter),verticalAlignment=Alignment.CenterVertically) {
            if(canPlay && short) PlayButton(state,focus,small=true)
            if (!item.live && state.duration>0) {
                val label=typography.labelSmall.copy(fontFamily=LocalFonts.current.family("time"))
                if (!short || !limited) Text(formatTime(state.preview ?: state.pos),Modifier.padding(start=6.dp),
                    style=label,color=Color.White,maxLines=1)
                TimeRail(state,Modifier.weight(1f).padding(horizontal=5.dp))
                if(!narrow) Text(formatTime(state.duration),style=label,color=Color.White,maxLines=1)
            } else {
                if(item.live) Text("直播",Modifier.padding(start=8.dp),color=signal,style=typography.labelMedium)
                Spacer(Modifier.weight(1f))
                if (short && item.live && item.stations.size>1) Tool(Icons.Outlined.SkipNext,"下一频道") { state.tune(item,1) }
            }
            if (!folded) Tool(Icons.Outlined.Fullscreen,if(activity.canRotate) "横屏全屏" else "全屏") { state.landscape() }
        }
    }
}

@Composable private fun RowScope.WatchTool(image: ImageVector,text: String,on: Boolean = false,action: () -> Unit) {
    Column(Modifier.weight(1f).heightIn(min = 58.dp).focusRing().clip(radius).clickable(role = Role.Button,onClick = action)
        .padding(horizontal = 2.dp,vertical = 6.dp),horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(image,null,Modifier.size(22.dp),tint = if(on) palette.tertiary else palette.onSurface)
        Text(text,style = typography.labelSmall,maxLines = 1,overflow = TextOverflow.Ellipsis,color = if(on) palette.tertiary else palette.onSurfaceVariant)
    }
}

@Composable internal fun NowPlaying(state: Overlay,item: Playback,modifier: Modifier,swap: (() -> Unit)? = null) {
    val model = state.model
    val service = state.engine
    val film = item.film
    val note = service.viewing
    val revision by state.store.revision.collectAsState()
    val saved = remember(revision,film.identity) { state.store.savedFilms("favorites").contains(film.identity) }
    val canSave = !item.live && !film.site.startsWith("ephemeral:") && item.cacheId.isBlank()
    val site = model.catalog.find(film.site)?.name
    var about by remember(item.film.identity) { mutableStateOf(false) }
    var saving by remember(item.film.identity) { mutableStateOf(false) }
    val canDownload = canSave && item.cloudSource.isEmpty() && !item.film.site.startsWith("server:") &&
        (item.episode.url.web() || EpisodeAddress.needsLookup(model.catalog.find(film.site),item.episode.url))
    val time by produceState(System.currentTimeMillis(),item.broadcast) {
        if (item.broadcast != null) while (true) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(30000) }
    }
    if (state.locked) {
        Box(modifier.background(ink),contentAlignment = Alignment.Center) {
            Artwork(film,true,Modifier.matchParentSize(),edge = true)
            Box(Modifier.matchParentSize().background(ink.copy(.85f)))
            Column(Modifier.padding(24.dp),horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(13.dp)) {
                Text(item.title,color = pearl,style = typography.titleLarge,maxLines = 2,overflow = TextOverflow.Ellipsis)
                if (!item.live) Text(formatTime(state.pos) + "  /  " + formatTime(state.duration),
                    color = pearl.copy(.83f),style = typography.titleMedium,fontFamily = LocalFonts.current.family("time"))
                CinemaButton("轻触解锁",Icons.Outlined.LockOpen,active = false) { state.locked = false; state.touch() }
            }
        }
        return
    }
    if (about) CinemaSheet("影片信息",{ about = false }) {
        FeedColumn(Modifier.fillMaxWidth(),tvBack=false,verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(film.name,style = typography.titleLarge)
            if (film.subtitle.isNotBlank()) Text(film.subtitle,style = typography.titleMedium)
            if (film.director.isNotBlank()) Text("导演  " + film.director,style = typography.bodyMedium)
            if (film.actor.isNotBlank()) Text("主演  " + film.actor,style = typography.bodyMedium)
            if (film.description.isNotBlank()) Text(film.description,style = typography.bodyMedium,color = palette.onSurfaceVariant)
            Entry("媒体信息",item.title,Icons.Outlined.Info) { about = false; state.drawer = Drawer.Info }
            Entry("播放设置","解码、画面、声音和网络",Icons.Outlined.Tune) { about = false; model.go(Screen.PlayerSettings) }
        }
    }
    if (saving) SaveEpisodes(model,DetailState(film,item.line,item.index)) { saving = false }
    val compact = LocalLayout.current.small || LocalLayout.current.width < 360.dp || LocalDensity.current.fontScale > 1.18f
    val list = key(film.identity) { rememberLazyListState() }
    FeedList(modifier,state=list,enabled=!about && !saving && state.drawer==null,tvBack=false,
        contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            val episode = item.episode.name.takeUnless { it == film.name }?.let { name ->
                remember(name) { if (cloudFileParts(name) == null) name else episodeDisplayName(name).substringBefore('\n') }
            }
            val parts = listOfNotNull(item.broadcast?.at(item.stationIndex,time)?.title,
                if (compact) episode else site, if (compact) site else episode,
                service.options.engine.uppercase().takeUnless { compact },
                state.pictureHeight.takeIf { it > 0 && !compact }?.let { "${it}P" })
                .filter(String::isNotBlank).distinct()
            val meta = parts.joinToString("  ·  ")
            val actions = @Composable {
                if (swap!=null) Tool(Icons.Outlined.SwapHoriz,"分栏换边",swap)
                if (canSave) Tool(if (saved) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,if(saved) "取消收藏" else "收藏") {
                    state.store.toggleFavorite(film)
                }
                if (canDownload) Tool(Icons.Outlined.Download,"下载") { saving = true }
                if (item.live) Tool(Icons.Outlined.Search,"搜索频道") { state.drawer = Drawer.Episodes }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().padding(start=16.dp,end=8.dp)) {
                val separate = maxWidth < 290.dp * LocalDensity.current.fontScale
                val title = @Composable {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text(film.name,Modifier.weight(1f,false),style=if(compact) typography.titleMedium else typography.titleLarge,
                            fontWeight=FontWeight.Bold,maxLines=2,overflow=TextOverflow.Ellipsis)
                        Icon(Icons.Outlined.ChevronRight,"影片信息",Modifier.size(20.dp),tint=palette.onSurfaceVariant)
                    }
                }
                val info = Modifier.heightIn(min=48.dp).focusRing().clip(radius)
                    .clickable(role=Role.Button,onClickLabel="影片信息") { about=true }
                if (separate) Column(Modifier.padding(vertical=4.dp)) {
                    Box(Modifier.fillMaxWidth().then(info),contentAlignment=Alignment.CenterStart) { title() }
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            for (part in parts.take(2)) Text(part,style=typography.bodySmall,color=palette.onSurfaceVariant,
                                maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        actions()
                    }
                } else Row(Modifier.fillMaxWidth().padding(top=13.dp,bottom=10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                    Column(Modifier.weight(1f).then(info),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        title()
                        Text(meta,style=typography.bodySmall,color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                    actions()
                }
            }
            val toolCount = (if (item.live) 4 else 5) + if (state.canSwitch(item)) 1 else 0
            val toolWidth = 48.dp * LocalDensity.current.fontScale.coerceIn(1f,1.75f)
            val toolSpace = LocalLayout.current.width - if (compact) 12.dp else 32.dp
            val slots = if (toolSpace>=toolWidth*toolCount) toolCount else
                minOf((toolCount+1)/2,(toolSpace/toolWidth).toInt().coerceAtLeast(2))
            FlowRow(Modifier.padding(horizontal=if(compact) 5.dp else 12.dp).fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Standard)
                .padding(horizontal=if(compact) 1.dp else 4.dp,vertical=3.dp),maxItemsInEachRow=slots) {
                if (state.canSwitch(item)) WatchTool(Icons.Outlined.SwapHoriz,"换源") { state.drawer = Drawer.Sources }
                if (!item.live) WatchTool(Icons.Outlined.Speed,if (state.speed == 1f) "倍速" else "${state.speed}×",state.speed != 1f) { state.drawer = Drawer.Speed }
                WatchTool(Icons.Outlined.HighQuality,"画质") { state.drawer = Drawer.Tracks }
                WatchTool(Icons.Outlined.ClosedCaption,"字幕",state.showText && (state.subtitle!=null ||
                    state.engine.captions.active.collectAsState().value ||
                    state.engine.quality.isTypeSelected(androidx.media3.common.C.TRACK_TYPE_TEXT))) { state.captions() }
                WatchTool(Icons.Outlined.Forum,"弹幕",state.showComments && state.comments.isNotEmpty()) { state.captions(comments = true) }
                if (!item.live) WatchTool(Icons.Outlined.Bedtime,"定时",note.remaining > 0 || note.minutesLeft > 0) { state.drawer = Drawer.Schedule }
                else WatchTool(Icons.Outlined.AspectRatio,"比例") {
                    state.ratio = (state.ratio+1)%ratios.size
                    model.alert(ratios[state.ratio].first)
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp,vertical = 10.dp),verticalArrangement = Arrangement.spacedBy(9.dp)) {
                VideoChoices(state,item)
                if (!item.live && item.currentLine.episodes.size == 1) {
                    if (film.description.isNotBlank()) Text(film.description,style = typography.bodyMedium,
                        color = palette.onSurfaceVariant,maxLines = 4,overflow = TextOverflow.Ellipsis)
                    Entry("片头片尾",if (note.timing.own) "本片专属" else "跟随全局",Icons.Outlined.Timelapse) { state.drawer = Drawer.Timing }
                    Entry("画面与声音","解码、渲染和网络",Icons.Outlined.Tune) { model.go(Screen.PlayerSettings) }
                }
                if (item.live && item.stations.size > 1) Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Outlined.SkipPrevious,"上一个频道") { model.play(LiveCodec.tune(item,Math.floorMod(item.stationIndex - 1,item.stations.size))) }
                    TextButton({ state.drawer = Drawer.Episodes },Modifier.weight(1f)) {
                        Text("频道  ${item.stationIndex + 1} / ${item.stations.size}",maxLines = 1,overflow = TextOverflow.Ellipsis)
                    }
                    Tool(Icons.Outlined.SkipNext,"下一个频道") { model.play(LiveCodec.tune(item,(item.stationIndex + 1) % item.stations.size)) }
                }
            }
        }
        if (item.live && item.stations.isNotEmpty()) {
            items(item.stations.size,key = { "channel.$it" }) { i ->
                val channel = item.stations[i]
                Box(Modifier.padding(horizontal = 6.dp)) {
                    Entry(channel.name,item.broadcast?.at(i,time)?.title ?: channel.group,
                        if (i == item.stationIndex) Icons.Outlined.GraphicEq else Icons.Outlined.LiveTv) {
                        if (i != item.stationIndex) model.play(LiveCodec.tune(item,i))
                    }
                }
            }
        }
    }
}
