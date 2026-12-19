package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import coil3.compose.SubcomposeAsyncImage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Let actions keep their touch targets. A too-short wordmark falls back to the logo. */
@Composable internal fun RowScope.RoomBrand() {
    CinemaMark(Modifier.size(24.dp))
    BoxWithConstraints(Modifier.weight(1f)) {
        val style = typography.titleMedium
        val text = androidx.compose.ui.text.rememberTextMeasurer()
        val width = text.measure("流光影院",style,softWrap=false).size.width
        if (constraints.maxWidth >= width) Text("流光影院",style = style,color = pearl, maxLines = 1)
    }
}

@Composable internal fun RoomCover(asset: String, title: String, summary: String, compact: Boolean = false,
    mark: @Composable RowScope.(PageLayer?) -> Unit = { RoomBrand() }, tools: @Composable RowScope.() -> Unit = {}, footer: (@Composable () -> Unit)? = null) {
    val landscape = LocalLayout.current.height < 540.dp || LocalLayout.current.small && !compact
    Box(Modifier.fillMaxWidth().stageEdge().background(ink)) {
        val backdrop = rememberPageLayer(asset == "television")
        Backdrop(asset,Modifier.matchParentSize().pageLayer(backdrop),Alignment.CenterEnd)
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            0f to ink.copy(.86f), .38f to ink.copy(.65f), .80f to ink.copy(.08f),1f to Color.Transparent)))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(ink.copy(.48f),Color.Transparent,ink.copy(.55f)))))
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(start = 19.dp,end = 12.dp,top = 4.dp,bottom = if (landscape) 24.dp else 36.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f),verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) { mark(backdrop) }
                tools()
            }
            if (!landscape) Spacer(Modifier.height(if (compact) 9.dp else 36.dp))
            Text(title,style = if (compact || landscape) typography.headlineMedium else typography.headlineLarge,
                color = pearl,fontWeight = FontWeight.Bold,maxLines = 1,overflow = TextOverflow.Ellipsis)
            if (summary.isNotEmpty() && !landscape) Text(summary,Modifier.padding(top = 6.dp),
                style = typography.bodyMedium,color = pearl.copy(.9f),maxLines = 2,overflow = TextOverflow.Ellipsis)
            if (footer != null) {
                Spacer(Modifier.height(if (landscape) 4.dp else 18.dp))
                footer()
            }
        }
    }
}

@Composable internal fun RoomEntry(title: String, text: String, icon: ImageVector, accent: Color,
                                   last: Boolean = false, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 70.dp).focusRing().clip(radius).menuAction(action)
        .padding(horizontal = 12.dp,vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(40.dp).glass(radius,Optic.Control,accent.copy(.12f)), contentAlignment = Alignment.Center) {
            Icon(icon,null,Modifier.size(22.dp),tint = accent)
        }
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title,style = typography.titleMedium,fontWeight = FontWeight.Medium)
            if (text.isNotEmpty()) Text(text,style = typography.bodySmall,color = palette.onSurfaceVariant,
                maxLines = 2,overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Outlined.ChevronRight,null,Modifier.size(19.dp),tint = palette.onSurfaceVariant)
    }
    if (!last) HorizontalDivider(Modifier.padding(start = 64.dp,end = 12.dp),color = palette.outlineVariant.copy(.6f))
}

@Composable internal fun BroadcastDate(now: Long, backdrop: PageLayer?) {
    val scale = LocalDensity.current.fontScale
    val space = (LocalLayout.current.width.value - 220) / scale
    val pattern = when { space < 104 -> "M/d"; space < 168 -> "M/d E"; else -> "M 月 d 日  E" }
    val clock = remember(pattern) { DateTimeFormatter.ofPattern(pattern,java.util.Locale.CHINESE).withZone(ZoneId.systemDefault()) }
    Box(Modifier.clip(glassPill)) {
        if (backdrop != null) GlassSample(backdrop,10.dp)
        Row(Modifier.glass(glassPill,Optic.Cinema,ink.copy(if (backdrop != null) .61f else .83f))
            .padding(horizontal=11.dp,vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(7.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.size(14.dp).background(signal.copy(.26f),CircleShape),contentAlignment = Alignment.Center) {
                Box(Modifier.size(7.dp).background(signal,CircleShape))
            }
            Text(clock.format(Instant.ofEpochMilli(now)),style = typography.labelLarge,fontWeight=FontWeight.SemiBold,
                maxLines = 1,overflow = TextOverflow.Ellipsis,color = Color.White,fontFamily = LocalFonts.current.family("time"))
        }
    }
}

// A single neutral, mid-tone surface also supports transparent white and black station logos.
// Reuse the glass tint and edge lighting, without a separate blur layer per scrolling row.
@Composable internal fun Modifier.stationGlass(hasLogo: Boolean, accent: Color): Modifier {
    val base = if (LocalGlass.current.light) Color(0xff58677c) else Color(0xff8393a8)
    return if (hasLogo) clip(radius).glass(radius,Optic.Cinema,base.copy(.87f))
    else clip(radius).glass(radius,Optic.Control,accent.copy(.14f))
}

@Composable internal fun ChannelRow(station: Channel, number: Int, show: Programme?, now: Long,
    marked: Boolean, active: Boolean, upcoming: Boolean, tune: () -> Unit, guide: () -> Unit, toggle: () -> Unit) {
    val accent = if (active) palette.tertiary else palette.secondary
    val preview = show != null && now !in show.start until show.end
    val small = LocalLayout.current.small
    val compact = small || LocalLayout.current.width < 364.dp || LocalDensity.current.fontScale >= 1.18f
    Row(Modifier.fillMaxWidth().heightIn(min = if(small) 62.dp else 78.dp).padding(horizontal = if(small) 6.dp else 12.dp).clip(radius)
        .then(if (active) Modifier.glass(radius,Optic.Control,accent.copy(.10f)) else Modifier),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = if(small) 62.dp else 74.dp).focusRing().clip(radius).clickable(role = Role.Button,
            onClickLabel = if (preview) "查看节目时间和回看" else "播放频道",onClick = if (preview) guide else tune).padding(start = 6.dp,top = 9.dp,bottom = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 9.dp else 13.dp),verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(if (small) 32.dp else if (compact) 40.dp else 46.dp).stationGlass(station.logo.web(),accent),
                contentAlignment = Alignment.Center) {
                val label: @Composable () -> Unit = {
                    if (active) Icon(Icons.Outlined.GraphicEq,"上次观看",tint = accent)
                    else Text(number.toString().padStart(2,'0'),style = typography.titleMedium,color = accent,
                        fontFamily = LocalFonts.current.family("time"),maxLines = 1)
                }
                if (station.logo.web()) SubcomposeAsyncImage(artworkModel(station.logo,station.fromPeer),null,Modifier.fillMaxSize().padding(5.dp),
                    contentScale = ContentScale.Fit, error = { Box(Modifier.fillMaxSize().background(palette.surface,radius),contentAlignment = Alignment.Center) { label() } })
                else label()
            }
            Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(station.name,style = typography.titleMedium,fontWeight = FontWeight.Bold,
                    maxLines = 1,overflow = TextOverflow.Ellipsis)
                val title = when {
                    show == null -> if (upcoming) "暂无后续节目" else "${station.group}  ·  ${station.urls.size} 条线路"
                    now in show.start until show.end -> show.title
                    else -> "${show.start.broadcastTime()}  ${show.title}"
                }
                Text(title,style = typography.bodySmall,
                    color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
                if (show != null && now in show.start until show.end) {
                    val pct = ((now - show.start).toFloat() / (show.end - show.start)).coerceIn(0f,1f)
                    Box(Modifier.fillMaxWidth().height(3.dp).background(palette.outlineVariant,CircleShape)) {
                        Box(Modifier.fillMaxWidth(pct).fillMaxHeight().background(LocalDaylight.current.indicator,CircleShape))
                    }
                }
            }
        }
        IconButton(if (preview) tune else guide,Modifier.size(48.dp).focusRing(CircleShape)) {
            Icon(if (preview) Icons.Outlined.LiveTv else Icons.Outlined.CalendarViewDay,if (preview) "看直播" else "节目单与线路",
                Modifier.size(22.dp),tint = if (preview) accent else palette.onSurfaceVariant)
        }
        IconButton(toggle,Modifier.size(48.dp).focusRing(CircleShape)) {
            Icon(if (marked) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,if (marked) "取消收藏" else "收藏频道",
                Modifier.size(22.dp),tint = if (marked) palette.tertiary else palette.onSurfaceVariant)
        }
    }
}
