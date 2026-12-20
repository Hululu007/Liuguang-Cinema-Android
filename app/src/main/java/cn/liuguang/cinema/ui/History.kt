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
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import java.time.*
import java.time.format.DateTimeFormatter

internal fun dateGroup(updated: Long, today: LocalDate, zone: ZoneId): String {
    if (updated <= 0L) return "更早"
    val date = Instant.ofEpochMilli(updated).atZone(zone).toLocalDate()
    return when (date) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> date.format(DateTimeFormatter.ofPattern(if (today.year == date.year) "M 月 d 日" else "yyyy 年 M 月 d 日"))
    }
}

@Composable internal fun HistoryRow(model: CinemaModel, film: Film, resume: Resume, selecting: Boolean,
    checked: Boolean, toggle: () -> Unit, remove: () -> Unit, remoteOnly: Boolean = false, allowBatch: Boolean = true) {
    val info = when {
        film.site == "local" -> "本地文件"
        film.site == "direct" -> "媒体链接"
        film.site == "bili" -> if (remoteOnly) "B 站云端" else "哔哩哔哩"
        film.site == "download" -> "离线下载"
        film.site.startsWith("server:") -> "媒体服务器"
        else -> model.catalog.find(film.site)?.name ?: "片源已移除"
    }
    val prefix = listOf(resume.episode.takeIf { it != film.name }.orEmpty(),info).filter(String::isNotEmpty).joinToString("  ·  ")
    val caption = when {
        resume.finished -> "已看完"
        resume.position <= 0L -> "从头播放"
        resume.duration > 0L -> formatTime(resume.position) + " / " + formatTime(resume.duration)
        else -> "看到 " + formatTime(resume.position)
    }
    val narrow = LocalLayout.current.width < 360.dp
    fun open() { if (selecting) toggle() else model.open(film,playNow = true) }
    Row(Modifier.fillMaxWidth().clip(radius).focusRing(radius,Optic.Card)
        .then(if (checked) Modifier.glass(radius,Optic.Control,palette.secondary.copy(.1f)) else Modifier)
        .semantics { if (selecting) selected = checked }
        .combinedClickable(role = Role.Button,onClickLabel = if (selecting) "选择" else "继续观看",
            onLongClickLabel = if (remoteOnly || !allowBatch) null else "批量管理",
            onLongClick = if (remoteOnly || !allowBatch) null else toggle,onClick = { open() }).padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.width(if (narrow) 100.dp else 126.dp).aspectRatio(1.52f).clip(radius)) {
            Artwork(film,true,Modifier.fillMaxSize(),edge = true)
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent,ink.copy(.48f)))))
            Icon(if (resume.finished) Icons.Outlined.Replay else Icons.Outlined.PlayArrow,null,
                Modifier.align(Alignment.Center).size(31.dp).background(ink.copy(.54f),CircleShape).padding(5.dp),tint = pearl)
            Box(Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(horizontal = 11.dp,vertical = 9.dp)
                .height(3.dp).background(pearl.copy(.3f),CircleShape)) {
                Box(Modifier.fillMaxWidth(if (resume.finished) 1f else resume.progress).fillMaxHeight().background(signal,CircleShape))
            }
        }
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(film.name,style = typography.titleMedium,fontWeight = FontWeight.Bold,maxLines = 2,overflow = TextOverflow.Ellipsis)
            Text(prefix,style = typography.bodySmall,color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
            Text(caption,style = typography.labelMedium,color = if (resume.finished) palette.onSurfaceVariant else palette.secondary,
                fontFamily = LocalFonts.current.family("time"),maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
        if (remoteOnly) Tool(Icons.Outlined.Info,"查看详情") { model.open(film) }
        else if (selecting) Checkbox(checked,{ toggle() })
        else {
            var menu by remember { mutableStateOf(false) }
            Box {
                Tool(Icons.Outlined.MoreVert,"观看记录选项") { menu = true }
                DropdownMenu(menu,{ menu = false }) {
                    if (film.site == "bili" || model.catalog.find(film.site) != null) DropdownMenuItem({ Text("查看详情") },{ menu = false; model.open(film) })
                    if (allowBatch) DropdownMenuItem({ Text("批量管理") },{ menu = false; toggle() })
                    DropdownMenuItem({ Text("移除记录") },{ menu = false; remove() })
                }
            }
        }
    }
}

@Composable internal fun MediaGateways(model: CinemaModel, openFile: () -> Unit, addFolder: () -> Unit) {
    val layout=LocalLayout.current
    if(layout.rail && layout.width>=730.dp) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Section("本地媒体")
                Panel {
                    RoomEntry("打开文件","播放视频或听音乐",Icons.Outlined.FileOpen,palette.secondary,action=openFile)
                    RoomEntry("添加文件夹","识别影片、封面、字幕和歌词",Icons.Outlined.CreateNewFolder,LocalPositive.current,true,addFolder)
                }
                Section("下载与设备")
                Panel {
                    RoomEntry("下载管理","下载进度与离线内容",Icons.Outlined.Download,palette.secondary) { model.go(Screen.Downloads) }
                    RoomEntry("投屏","在另一块屏幕上继续播放",Icons.Outlined.Cast,palette.tertiary,true) { model.go(Screen.Cast) }
                }
            }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Section("在线服务")
                Panel {
                    RoomEntry("哔哩哔哩","收藏夹、追番、追剧",Icons.Outlined.SmartDisplay,palette.tertiary) { model.go(Screen.Bili) }
                    RoomEntry("云盘","账号与个人文件",Icons.Outlined.Cloud,LocalPositive.current) { model.go(Screen.Cloud) }
                    RoomEntry("媒体服务器","WebDAV、Jellyfin 和 Emby",Icons.Outlined.Dns,palette.secondary,true) { model.go(Screen.Server) }
                }
                LinkCard(model)
            }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Section("本地媒体")
        Panel {
            RoomEntry("打开文件","播放视频或听音乐",Icons.Outlined.FileOpen,palette.secondary,action = openFile)
            RoomEntry("添加文件夹","识别影片、封面、字幕和歌词",Icons.Outlined.CreateNewFolder,LocalPositive.current,true,addFolder)
        }
        Section("在线服务")
        MediaServices(model)
    }
}
