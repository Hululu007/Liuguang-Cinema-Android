package cn.liuguang.cinema.ui

import android.content.Intent
import android.provider.CalendarContract
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AltRoute
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.launch
import java.time.*
import java.time.format.DateTimeFormatter

private val hourFormat = DateTimeFormatter.ofPattern("HH:mm")
private val broadcastDate = DateTimeFormatter.ofPattern("M 月 d 日  E",java.util.Locale.CHINESE)
internal fun Long.broadcastTime() = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).format(hourFormat)
internal fun Long.broadcastDay(now: Long): String {
    val local = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
    return when (local) {
        today -> "今天"
        today.plusDays(1) -> "明天"
        today.minusDays(1) -> "昨天"
        else -> local.format(broadcastDate)
    }
}

@Composable private fun ProgrammeRow(model: CinemaModel, channel: Channel, slot: Programme, now: Long, tune: () -> Unit) {
    val context = LocalContext.current
    val sky = LocalDaylight.current
    val active = now in slot.start until slot.end
    val later = slot.start > now
    val replay = if (later || active) null else LiveCodec.replay(channel,slot,now)
    val action = when {
        active -> "直播"
        later -> "加日历"
        replay != null -> "回看"
        else -> "已结束"
    }
    val color = if (active) sky.onChoice else palette.onSurface
    val muted = if (active) sky.onChoice else palette.onSurfaceVariant
    Row(Modifier.fillMaxWidth().then(if (active) Modifier.testTag("current-programme") else if (later) Modifier.testTag("upcoming-programme") else Modifier).heightIn(min = 72.dp).focusRing(radius).clip(radius)
        .then(if (active) Modifier.glass(radius,Optic.Control,sky.choice) else Modifier)
        .clickable(enabled = active || later || replay != null,role = Role.Button,onClickLabel = action) {
            when {
                active -> tune()
                replay != null -> model.play(Playback(singleFilm(slot.title,replay,"ephemeral:replay"),publicOnly=channel.fromPeer))
                later -> {
                    // Calendar review is always handled by the user's calendar app. There is no calendar permission.
                    val intent = Intent(Intent.ACTION_INSERT,CalendarContract.Events.CONTENT_URI)
                        .putExtra(CalendarContract.Events.TITLE,(channel.name + " · " + slot.title).take(240))
                        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME,slot.start)
                        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME,slot.end)
                    runCatching { context.startActivity(intent) }.onFailure { model.alert("找不到支持添加日程的日历") }
                }
            }
        }.padding(horizontal = 12.dp,vertical = 10.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(slot.start.broadcastTime(),style = typography.titleSmall,color = muted,fontFamily = LocalFonts.current.family("time"))
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(slot.title,style = typography.titleMedium,fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                color = color,maxLines = 2,overflow = TextOverflow.Ellipsis)
            if (active) {
                val fraction = (now - slot.start).toFloat() / (slot.end-slot.start).coerceAtLeast(1)
                Box(Modifier.fillMaxWidth().height(3.dp).background(muted.copy(.2f),CircleShape)) {
                    Box(Modifier.fillMaxWidth(fraction.coerceIn(0f,1f)).fillMaxHeight().background(color,CircleShape))
                }
                Text("还剩 ${((slot.end-now+59999)/60000).coerceAtLeast(1)} 分钟",style = typography.labelSmall,color = muted)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (later || active || replay != null) Icon(if (later) Icons.Outlined.EventAvailable else if (active) Icons.Outlined.GraphicEq
                else Icons.Outlined.Replay,null,Modifier.size(18.dp),tint = if (active) color else sky.link)
            Text(action,style = typography.labelMedium,color = if (!active && (later || replay != null)) sky.link else muted)
        }
    }
}

@Composable internal fun ProgrammeGuide(model: CinemaModel, channel: Channel, slots: List<Programme>, now: Long,
                                   jumpTo: Long?, guideSettings: () -> Unit, tune: (Int) -> Unit) {
    val cutoff = remember(channel) { now - 7L*86400000L }
    val rows = remember(slots,cutoff) { slots.filter { it.end > cutoff }.sortedBy(Programme::start) }
    val today = rows.indexOfFirst { it.end > now }.takeIf { it >= 0 } ?: rows.lastIndex.coerceAtLeast(0)
    val state = key(channel.key,rows.firstOrNull()?.start,jumpTo) {
        val start = rows.indexOfFirst { it.start == jumpTo }.takeIf { it >= 0 } ?: today
        rememberLazyListState(initialFirstVisibleItemIndex = start)
    }
    val scope = rememberCoroutineScope()
    val layout = LocalLayout.current
    val reduced = layout.reduce
    val close = layout.small || layout.tv && layout.height < 620.dp

    var lines by remember(channel.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(horizontal = if(layout.small) 10.dp else 16.dp),verticalArrangement = Arrangement.spacedBy(if(close) 1.dp else 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp),verticalAlignment = Alignment.CenterVertically) {
            Text(channel.name,Modifier.weight(1f),style = if(close) typography.titleLarge else typography.headlineMedium,fontWeight = FontWeight.Bold,
                maxLines = 2,overflow = TextOverflow.Ellipsis)
            if(channel.urls.size>1) Box {
                Tool(Icons.AutoMirrored.Outlined.AltRoute,"切换线路") { lines=true }
                DropdownMenu(lines,{ lines=false }) {
                    channel.urls.indices.forEach { line ->
                        DropdownMenuItem(text={ Text(channel.lineName(line)) },onClick={ lines=false; tune(line) })
                    }
                }
            }
            if(layout.small) Tool(Icons.Outlined.PlayCircle,"看直播") { tune(0) }
            else Action("看直播",Icons.Filled.PlayArrow,true) { tune(0) }
        }
        if (rows.isEmpty()) Hint("这个频道暂时没有节目单，仍可直接收看。","设置节目单",guideSettings)
        else {
            val currentDay by remember(rows,now,state) { derivedStateOf {
                rows.getOrNull(state.firstVisibleItemIndex)?.start?.broadcastDay(now).orEmpty()
            } }
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Text(currentDay,Modifier.weight(1f),style = typography.titleMedium,fontWeight = FontWeight.Bold)
                TextButton({ scope.launch { if (reduced) state.scrollToItem(today) else state.animateScrollToItem(today) } }) {
                    Icon(Icons.Outlined.MyLocation,null,Modifier.size(17.dp))
                    Text(" 回到现在")
                }
            }
            FeedList(state=state,enabled=model.screen == Screen.Live,bottom=phoneDockClearance,tvBack=false,
                contentPadding = PaddingValues(bottom = if(layout.rail) 16.dp else phoneDockClearance)) {
                itemsIndexed(rows) { index, slot ->
                    if (index > 0 && currentDay != slot.start.broadcastDay(now) && rows[index-1].start.broadcastDay(now) != slot.start.broadcastDay(now)) {
                        Text(slot.start.broadcastDay(now),Modifier.padding(start = 12.dp,top = 16.dp,bottom = 6.dp),
                            style = typography.titleMedium,fontWeight = FontWeight.Bold)
                    }
                    ProgrammeRow(model,channel,slot,now) { tune(0) }
                }
            }
        }
    }
}
