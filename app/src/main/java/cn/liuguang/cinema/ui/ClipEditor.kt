package cn.liuguang.cinema.ui

import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import java.io.File

/** Only chosen local documents can be clipped. Keep temporary bytes in the app cache until
 * encoding finishes. Ask the user for a destination only after a valid muxed clip exists. */
@Composable internal fun ClipEditor(state: Overlay, item: Playback) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = remember(item) { item.episode.url.toUri() }
    val start = remember(item) { state.player.currentPosition.coerceAtLeast(0) }
    var length by remember(item) { mutableIntStateOf(5) }
    val remaining = (state.duration-start).coerceAtLeast(0)
    val actual = minOf(remaining,length*1000L)
    var video by remember(item) { mutableStateOf<MovieClip.Input?>(null) }
    var failure by remember(item) { mutableStateOf("") }
    var silent by remember(item) { mutableStateOf(false) }
    var region by remember(item) { mutableStateOf<ClipRegion?>(null) }
    var working by remember(item) { mutableStateOf<Job?>(null) }
    var percent by remember { mutableFloatStateOf(0f) }
    var prepared by remember { mutableStateOf<File?>(null) }
    var copying by remember { mutableStateOf(false) }
    var usingRoi by remember { mutableStateOf(false) }
    val busy = working != null || prepared != null || copying
    LaunchedEffect(item) {
        if (item.film.site != "local" || item.audio || item.live || uri.providerItem() == null) {
            state.dismissDrawer()
            return@LaunchedEffect
        }
        try {
            val input = MovieClip.inspect(context,uri)
            video = input
            silent = !input.keepAudio
            if (input.roiEncoder != null) region = ClipRegion(.5f,.5f)
        } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { failure = (ex as? UserProblem)?.message ?: "无法读取本地视频格式" }
    }
    DisposableEffect(item) {
        onDispose {
            working?.cancel()
            if (!copying) prepared?.delete()
            state.activity.returningFromFiles = false
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { chosen ->
        state.activity.returningFromFiles = false
        val file = prepared ?: return@rememberLauncherForActivityResult
        if (chosen.providerItem() == null || chosen == uri) {
            file.delete()
            prepared = null
            if (chosen == uri) failure = "请选择新的文件名"
        } else {
            copying = true
            state.model.work {
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(checkNotNull(chosen),"wt")?.use { output ->
                            file.inputStream().use { it.copyTo(output) }
                        } ?: throw UserProblem("无法写入这个位置")
                    }
                    state.model.alert(if (usingRoi) "已保存重点区域编码片段" else "已保存视频片段")
                    if (state.drawer == Drawer.Clip && state.engine.current?.historyKey == item.historyKey) state.dismissDrawer()
                } finally {
                    file.delete()
                    prepared = null
                    copying = false
                }
            }
        }
    }
    fun export() {
        if (busy) return
        failure = ""
        percent = 0f
        working = scope.launch {
            var temp: File? = null
            try {
                val file = File.createTempFile("cinema-clip-",".mp4",context.cacheDir)
                temp = file
                val result = MovieClip.encode(context,uri,file,start,actual,region,!silent) { progress ->
                    withContext(Dispatchers.Main.immediate) { percent = progress }
                }
                ensureActive()
                if (state.drawer != Drawer.Clip || item.historyKey != state.engine.current?.historyKey) return@launch
                usingRoi = result.roi
                prepared = file
                state.activity.returningFromFiles = true
                save.launch("流光片段-${System.currentTimeMillis()}.mp4")
                temp = null
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                prepared = null
                state.activity.returningFromFiles = false
                failure = (ex as? UserProblem)?.message ?: if (region != null) "重点区域编码失败，可关闭后重新导出" else "无法导出，请核对设备编码能力或剩余空间"
            } finally {
                temp?.delete()
                working = null
            }
        }
    }

    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (failure.isNotBlank()) Text(failure,color = palette.error)
        val input = video
        if (input == null) {
            if (failure.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        val preview by produceState<android.graphics.Bitmap?>(null,item,start) {
            value = MediaExtras.preview(context,item,start,false)
        }
        Box(Modifier.align(Alignment.CenterHorizontally).heightIn(max = 222.dp).aspectRatio(input.aspect)
            .clip(radius).background(Color.Black).then(if (!busy && region != null) Modifier.pointerInput(input) {
                detectTapGestures { tap -> region = ClipRegion(tap.x/size.width,tap.y/size.height) }
            } else Modifier)) {
            preview?.let { Image(it.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale = ContentScale.FillBounds) }
            region?.let { roi ->
                Canvas(Modifier.fillMaxSize()) {
                    val top = Offset((roi.centerX-roi.halfWidth)*size.width,(roi.centerY-roi.halfHeight)*size.height)
                    val extent = Size(size.width*roi.halfWidth*2,size.height*roi.halfHeight*2)
                    drawRect(Color.Black.copy(.48f),top,extent,style = Stroke(4.dp.toPx()))
                    drawRect(pearl,top,extent,style = Stroke(1.8.dp.toPx()))
                    drawCircle(pearl,3.dp.toPx(),Offset(size.width*roi.centerX,size.height*roi.centerY))
                }
            }
        }
        Text("${formatTime(start)} – ${formatTime(start+actual)}  ·  ${input.width} × ${input.height}",style = typography.titleMedium)
        if (!busy) {
            Tags(listOf("5 秒","10 秒","15 秒"),length/5-1) { length = (it+1)*5 }
            if (input.roiEncoder != null) {
                Toggle("重点区域编码","点击预览选择画面中优先保留细节的部分",region != null) {
                    region = if (it) ClipRegion(.5f,.5f) else null
                }
                if (region != null) Tags(listOf("居中","左侧","右侧","字幕区"),-1) {
                    region = when (it) {
                        1 -> ClipRegion(.25f,.5f)
                        2 -> ClipRegion(.75f,.5f)
                        3 -> ClipRegion(.5f,.86f,.43f,.125f)
                        else -> ClipRegion(.5f,.5f)
                    }
                }
            } else Text("当前编码器未提供 ROI，将按整帧导出 H.264。",style = typography.bodySmall,color = palette.onSurfaceVariant)
            if (input.keepAudio) Toggle("保留原声","复制原始 AAC 音轨",!silent) { silent = !it }
            else if (input.hasAudio) Text("原音轨不是 AAC，只能导出静音片段。",style = typography.bodyMedium)
            if (actual < 300) Text("请将进度条向前拖动，再选择导出。",color = palette.error)
            Action(if (input.hasAudio && silent) "导出静音片段" else "导出片段",Icons.Outlined.FileDownload,true,actual >= 300,Modifier.fillMaxWidth(),{ export() })
        } else {
            LinearProgressIndicator(progress = { percent },modifier = Modifier.fillMaxWidth())
            if (working != null) TextButton({ working?.cancel() }) { Text("取消编码") }
            else Text(if (copying) "正在写入…" else "选择保存位置")
        }
    }
}
