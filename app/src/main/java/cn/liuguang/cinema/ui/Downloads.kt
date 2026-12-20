@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.offline.Download
import cn.liuguang.cinema.*
import cn.liuguang.cinema.player.Offline
import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.delay

fun formatBytes(bytes: Long) = when {
    bytes < 0 -> "未知大小"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
    else -> "%.2f GB".format(bytes / 1073741824.0)
}

private fun Download.actionable() = state == Download.STATE_DOWNLOADING || state == Download.STATE_QUEUED || state == Download.STATE_STOPPED

@Composable private fun TransferRow(model: CinemaModel,row: Download, title: String, height: Int, speed: Long,
    waiting: String, refresh: () -> Unit, remove: () -> Unit) {
    val context = LocalContext.current
    val complete = row.state == Download.STATE_COMPLETED
    val failed = row.state == Download.STATE_FAILED
    val paused = row.state == Download.STATE_STOPPED
    val fraction = row.percentDownloaded / 100f
    val status = when (row.state) {
        Download.STATE_COMPLETED -> "可离线播放"
        Download.STATE_DOWNLOADING -> if (speed > 0L) formatBytes(speed) + "/s" else "下载中"
        Download.STATE_STOPPED -> "已暂停"
        Download.STATE_FAILED -> "下载中断"
        Download.STATE_REMOVING -> "正在移除"
        Download.STATE_RESTARTING -> "正在重启"
        else -> waiting.ifBlank { "等待下载" }
    }
    val label = when {
        complete -> "离线播放"
        failed -> "重试"
        paused -> "继续"
        else -> "暂停"
    }
    fun perform() {
        model.work {
            when {
                complete -> model.play(Offline.play(row))
                failed -> Offline.retry(context,row)
                row.actionable() -> Offline.pause(context,row,!paused)
            }
            if (!complete) { delay(180); refresh() }
        }
    }
    Row(Modifier.fillMaxWidth().glass(largeRadius,Optic.Standard).padding(start = 13.dp,end = 5.dp,top = 8.dp,bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clip(radius).clickable(enabled = complete,onClickLabel = "离线播放") { perform() }
            .padding(vertical = 6.dp,horizontal = 3.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title,style = typography.titleMedium,fontWeight = FontWeight.SemiBold,maxLines = 2,overflow = TextOverflow.Ellipsis)
            if (!complete && !failed && fraction >= 0) Box(Modifier.fillMaxWidth().height(4.dp).background(palette.outlineVariant,CircleShape)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f,1f))
                    .background(if (paused) palette.onSurfaceVariant else palette.tertiary,CircleShape))
            }
            val size = formatBytes(row.bytesDownloaded) + if (row.contentLength > 0 && !complete) " / ${formatBytes(row.contentLength)}" else ""
            val quality = if (height > 0) "${height}p  ·  " else ""
            Text(quality + size,style = typography.bodySmall,color = palette.onSurfaceVariant)
            Text(status + if (fraction >= 0 && !complete) "    ${row.percentDownloaded.toInt().coerceIn(0,100)}%" else "",
                style = typography.labelMedium,color = when { failed -> palette.error; complete -> LocalPositive.current; else -> palette.secondary })
        }
        if (complete || failed || row.actionable()) IconButton({ perform() },Modifier.size(48.dp)) {
            Box(Modifier.size(38.dp).background(if (complete) palette.primary else palette.primaryContainer,CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(when { complete || paused -> Icons.Outlined.PlayArrow; failed -> Icons.Outlined.Refresh; else -> Icons.Outlined.Pause },
                    label,Modifier.size(21.dp),tint = if (complete) palette.onPrimary else palette.secondary)
            }
        }
        if (row.state != Download.STATE_REMOVING) Tool(Icons.Outlined.DeleteOutline,"删除下载",remove)
    }
}

@Composable fun Downloads(model: CinemaModel) {
    val context = LocalContext.current
    val layout = LocalLayout.current
    var tasks by remember { mutableStateOf<List<Download>?>(null,neverEqualPolicy()) }
    var error by remember { mutableStateOf("") }
    var drop by remember { mutableStateOf<Download?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var speed by remember { mutableStateOf(emptyMap<String,Long>()) }
    var unmetered by remember { mutableStateOf(model.store.flag("download.unmetered")) }
    var waiting by remember { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(-1) }
    var group by rememberSaveable { mutableStateOf("") }
    var options by remember { mutableStateOf(false) }
    val guide = rememberPermissionGuide()
    var permTick by remember { mutableIntStateOf(0) }
    val hasMediaAccess = remember(permTick, context) {
        SystemIntegration.hasMediaVisual(context) && SystemIntegration.hasMediaAudio(context)
    }
    val mediaPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permTick++
        if (result.values.any { it }) model.alert(if (SystemIntegration.hasFullMediaVisual(context) &&
            SystemIntegration.hasMediaAudio(context)) "已允许访问媒体" else "将只读取你允许的媒体")
        else model.alert("未授予媒体权限，可在系统权限与设备适配中重新开启")
    }
    val cacheFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val ok = LocalFiles.remember(context.contentResolver, uri)
            if (ok) {
                model.store.put("download.exportDir", uri.toString())
                permTick++
                model.alert("已授权下载与缓存目录")
            } else model.alert("未能保存目录授权，请重试")
        }
    }
    val revision by model.store.roomRevision.collectAsState()
    val info by produceState(org.json.JSONObject(),model.store,revision) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { model.store.json("downloads") }
    }
    var freeSpace by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(refresh) {
        error = ""
        try {
            // Media3 binds its manager to the main looper. Give the surface
            // its first frame first, then read the download index on IO.
            withFrameNanos { }
            var time = 0L
            var last = emptyMap<String,Long>()
            while (true) {
                val current = Offline.storageRows(context)
                freeSpace = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.noBackupFilesDir.usableSpace
                }
                val now = SystemClock.elapsedRealtime()
                val bytes = current.associate { it.request.id to it.bytesDownloaded }
                speed = bytes.mapValues { (id,n) ->
                    if (time == 0L || now <= time) 0L else ((n - (last[id] ?: n)) * 1000 / (now - time)).coerceAtLeast(0L)
                }
                last = bytes
                time = now
                val missing = Offline.get(context).notMetRequirements
                waiting = when {
                    missing and Requirements.DEVICE_STORAGE_NOT_LOW != 0 -> "存储空间不足"
                    missing and Requirements.NETWORK_UNMETERED != 0 -> "等待非计费网络"
                    missing and Requirements.NETWORK != 0 -> "等待网络"
                    else -> ""
                }
                tasks = current
                if (tab < 0) tab = if (current.isNotEmpty() && current.all { it.state == Download.STATE_COMPLETED }) 1 else 0
                delay(if (current.any { it.state == Download.STATE_DOWNLOADING }) 950 else 2100)
            }
        } catch (ex: Exception) {
            if (ex is kotlinx.coroutines.CancellationException) throw ex
            error = ex.forUser()
        }
    }
    val all = tasks.orEmpty()
    val done = all.count { it.state == Download.STATE_COMPLETED }
    val queue = all.filter(Download::actionable)
    val pause = queue.any { it.state != Download.STATE_STOPPED }
    fun settings() { options = true }
    Column(Modifier.fillMaxSize()) {
        if (!layout.rail) {
            Box(Modifier.fillMaxWidth().stageEdge(layout.height > 520.dp).background(ink)) {
                Backdrop("archive",Modifier.matchParentSize(),Alignment.CenterEnd)
                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(ink,ink.copy(.85f),ink.copy(.36f)))))
                Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(horizontal = 10.dp,vertical = 7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LensButton(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { model.back() }
                        Text("离线下载",Modifier.weight(1f).padding(start = 9.dp),style = typography.titleLarge,
                            color = pearl,fontWeight = FontWeight.Bold)
                        LensButton(Icons.Outlined.Tune,"下载设置",action = { settings() })
                    }
                    if (layout.height > 520.dp) {
                        Text(formatBytes(all.sumOf { it.bytesDownloaded }),Modifier.padding(start = 12.dp,top = 15.dp),
                            style = typography.headlineLarge,color = pearl,fontWeight = FontWeight.Bold,
                            fontFamily = LocalFonts.current.family("time"))
                        Text("已下载  ·  可用空间 ${freeSpace?.let(::formatBytes) ?: "—"}",
                            Modifier.padding(start = 12.dp,top = 4.dp,bottom = 30.dp),style = typography.bodySmall,color = pearl.copy(.91f))
                    }
                }
            }
        } else Head("下载管理",{ model.back() }) { Tool(Icons.Outlined.Tune,"下载设置",{ settings() }) }
        if (tab < 0 && tasks == null && error.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f),contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Column
        }
        CategoryStrip(listOf("下载中  ${all.size - done}","已完成  $done"),tab.coerceAtLeast(0)) { tab = it; group = "" }
        JoinedPages(tab.coerceAtLeast(0),listOf(0,1),Modifier.weight(1f),onSwipe={ tab = it; group = "" }) { panel ->
            val section = all.filter { (it.state == Download.STATE_COMPLETED) == (panel == 1) }
            val groups = section.mapNotNull { info.optJSONObject(it.request.id)?.text("album") }.filter(String::isNotBlank).distinct()
            val chosen = pageContent(panel == tab,group).takeIf { it in groups }.orEmpty()
            val shown = section.filter { chosen.isEmpty() || info.optJSONObject(it.request.id)?.text("album") == chosen }
            val state = key(panel,chosen) { rememberLazyListState() }
            FeedList(Modifier.fillMaxSize(),state,enabled=panel == tab && model.screen == Screen.Downloads,
                contentPadding = PaddingValues(layout.edge,6.dp,layout.edge,28.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp)) {
                if (error.isNotEmpty()) item { Hint(error,"重试") { refresh++ } }
                else if (tasks == null) item { CircularProgressIndicator() }
                else if (all.isEmpty()) item {
                    Panel {
                        RoomEntry("选择影片下载","在详情页点下载，选择画质和集数。",Icons.Outlined.Movie,palette.secondary) { model.go(Screen.Home) }
                        RoomEntry("下载网络",if (unmetered) "只使用非计费网络" else "允许使用移动数据",Icons.Outlined.Wifi,
                            LocalPositive.current,true,{ settings() })
                    }
                } else if (section.isEmpty()) item {
                    Hint(if (panel == 1) "暂无已完成的下载。" else "下载队列已清空。",if (panel == 1) "查看队列" else "查看已下载") { tab = 1-tab; group = "" }
                } else {
                    if (panel == 0) item {
                        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                            val note = waiting.ifBlank { if (unmetered) "仅非计费网络" else "允许移动数据" }
                            Text(note,Modifier.weight(1f),style = typography.bodySmall,color = palette.onSurfaceVariant)
                            if (queue.isNotEmpty()) TextButton({
                                model.work { Offline.pauseAll(context,pause); delay(220); refresh++ }
                            }) { Text(if (pause) "全部暂停" else "全部继续") }
                        }
                    }
                    if (groups.size > 1) item {
                        Tags(listOf("全部") + groups,groups.indexOf(chosen)+1) { group = groups.getOrNull(it-1).orEmpty() }
                    }
                    items(shown,key = { it.request.id }) { row ->
                        val meta = info.optJSONObject(row.request.id)
                        TransferRow(model,row,meta?.text("title") ?: "离线媒体",meta?.optInt("height") ?: 0,
                            speed[row.request.id] ?: 0L,waiting,{ refresh++ },{ drop = row })
                    }
                }
            }
        }
    }
    if (options) Form("下载设置",{ options = false }) {
        Toggle("仅使用非计费网络","按系统网络标记判断，包括未设流量上限的 Wi-Fi。",unmetered) {
            Offline.onlyUnmetered(context,it); unmetered = it; refresh++
        }
        Text("最多同时下载 2 集。存储空间不足时自动暂停，释放空间后继续。",style = typography.bodyMedium)
        Action("刷新下载状态",Icons.Outlined.Refresh) { options = false; refresh++ }
        Text("文件与媒体",style = typography.titleMedium)
        Text("离线播放无需相册权限。浏览手机媒体或指定目录时可单独授权。",
            style = typography.bodySmall,color = palette.onSurfaceVariant)
        if (!hasMediaAccess) Entry("访问本机媒体","浏览系统允许的照片、视频和音频",Icons.Outlined.PermMedia) {
            options = false
            guide.explain(PermissionUse.Media) {
                val req = SystemIntegration.allMediaPermissions()
                if (req.isNotEmpty()) runCatching { mediaPermLauncher.launch(req) }
                    .onFailure { model.alert("可在系统设置中检查媒体权限") }
            }
        }
        Entry("授权文件目录","在系统文件选择器中指定文件夹",Icons.Outlined.FolderOpen) {
            options = false
            guide.explain(PermissionUse.DownloadFolder) {
                runCatching { cacheFolderPicker.launch(null) }
                    .onFailure { model.alert("设备没有提供目录选择器") }
            }
        }
    }
    drop?.let { row ->
        Confirm("移除这条下载？", "将删除所选媒体的离线分片和下载记录。", "移除", { drop = null }) {
            drop = null
            model.work { Offline.delete(context,row); delay(180); refresh++ }
        }
    }
}
