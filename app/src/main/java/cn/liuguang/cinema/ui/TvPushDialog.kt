package cn.liuguang.cinema.ui

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.MagnetStream
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlinx.coroutines.*

private val tvPushAudioExt = setOf("mp3", "m4a", "flac", "aac", "ogg", "opus", "wav", "ape", "wma", "alac", "dsf", "dff", "mka")

/**
 * TV-mode QR code dialog backed by TvPushServer.
 * Users scan with any phone on the same Wi-Fi/LAN to push repositories, config files,
 * video/live links, magnet links, or cloud shares straight to the TV.
 */
@Composable internal fun TvPushDialog(model: CinemaModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val closeFocus = remember { FocusRequester() }
    var hosts by remember { mutableStateOf<List<String>>(emptyList()) }
    var hostIndex by remember { mutableIntStateOf(0) }
    var port by remember { mutableIntStateOf(0) }
    var token by remember { mutableStateOf("") }
    var startupError by remember { mutableStateOf("") }
    val logs = remember { mutableStateListOf<String>() }

    fun pushLog(text: String) {
        scope.launch(Dispatchers.Main) {
            logs.add(0, text)
            if (logs.size > 6) logs.removeAt(logs.lastIndex)
        }
    }

    fun handlePush(item: TvPushServer.PushItem): TvPushServer.PushResult {
        val raw = item.content.trim()
        if (raw.isEmpty()) return TvPushServer.PushResult(false, "内容不能为空")
        return when (item.type) {
            "media" -> {
                val share = CloudShare.parse(raw)
                when {
                    share != null -> {
                        pushLog("收到${share.provider.label}分享链接")
                        scope.launch(Dispatchers.Main) {
                            model.promptTvPush = false
                            model.shareInput = raw
                        }
                        TvPushServer.PushResult(true, "已发送到电视端打开${share.provider.label}分享")
                    }
                    MagnetStream.isMagnet(raw) -> {
                        pushLog("收到磁力链接，正在解析节点…")
                        scope.launch(Dispatchers.Main) {
                            model.promptTvPush = false
                            model.alert("正在解析推送的磁力资源，请稍候…")
                            model.work {
                                val opened = MagnetStream.open(context, raw, item.name)
                                model.play(opened)
                            }
                        }
                        TvPushServer.PushResult(true, "已发送到电视端，正在解析磁力节点")
                    }
                    raw.web() || raw.startsWith("rtsp://", true) || raw.startsWith("rtmp://", true) || raw.startsWith("rtmps://", true) -> {
                        val audio = raw.substringBefore('?').substringAfterLast('.').lowercase() in tvPushAudioExt
                        val title = item.name.ifBlank { raw.label() }
                        val private = raw.contains('?') || raw.contains('#') || !raw.web()
                        val film = singleFilm(title, raw, if (private) "ephemeral:direct" else "direct")
                        pushLog("播放：$title")
                        scope.launch(Dispatchers.Main) {
                            model.promptTvPush = false
                            model.play(Playback(film.copy(remark = if (audio) "音乐" else "视频"), audio = audio))
                        }
                        TvPushServer.PushResult(true, "已发送到电视端开始播放")
                    }
                    else -> TvPushServer.PushResult(false, "请填写有效的视频/直播/磁力或网盘分享链接")
                }
            }
            else -> {
                val links = RepositoryInput.addresses(raw)
                if (links.size > RepositoryInput.ADDRESS_LIMIT) {
                    return TvPushServer.PushResult(false, "单次最多推送 ${RepositoryInput.ADDRESS_LIMIT} 条仓库地址")
                }
                when {
                    links.size > 1 -> {
                        pushLog("导入 ${links.size} 个仓库地址")
                        scope.launch(Dispatchers.Main) { model.importAddresses(links) }
                        TvPushServer.PushResult(true, "已推送 ${links.size} 条仓库地址，电视端正在导入")
                    }
                    links.size == 1 -> {
                        val label = item.name.ifBlank { links.single().label() }
                        pushLog("导入仓库：$label")
                        scope.launch(Dispatchers.Main) { model.importSource(links.single(), name = item.name) }
                        TvPushServer.PushResult(true, "已推送仓库链接，电视端正在导入")
                    }
                    else -> {
                        val label = item.name.ifBlank { "扫码推送的仓库" }
                        pushLog("导入配置：$label")
                        scope.launch(Dispatchers.Main) {
                            model.importSource("file:" + raw.sha256(), raw, label)
                        }
                        TvPushServer.PushResult(true, "已上传配置文本，电视端正在导入")
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        val server = TvPushServer(onPush = ::handlePush)
        val job = scope.launch(Dispatchers.IO) {
            try {
                val boundPort = server.start()
                ensureActive()
                val detected = TvPushServer.lanAddresses()
                withContext(Dispatchers.Main) {
                    port = boundPort
                    token = server.token
                    hosts = detected
                    if (detected.isEmpty()) startupError = "未检测到局域网 IP，请检查电视 Wi-Fi 或网线连接"
                }
            } catch (e: CancellationException) {
                // Disposal may have run just before the IO thread acquired the listener.
                server.stop()
                throw e
            } catch (ex: Exception) {
                server.stop()
                withContext(Dispatchers.Main) {
                    startupError = ex.message ?: "无法启动扫码推送服务"
                }
            }
        }
        onDispose {
            job.cancel()
            server.stop()
        }
    }

    val activeHost = hosts.getOrNull(hostIndex.coerceIn(0, (hosts.size - 1).coerceAtLeast(0))).orEmpty()
    val pushUrl = remember(activeHost, port, token) {
        if (activeHost.isNotBlank() && port > 0 && token.isNotBlank()) "http://$activeHost:$port/?t=$token" else ""
    }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(pushUrl) {
        qrBitmap = if (pushUrl.isBlank()) null else withContext(Dispatchers.Default) {
            runCatching { BarcodeEncoder().encodeBitmap(pushUrl, BarcodeFormat.QR_CODE, 440, 440) }.getOrNull()
        }
    }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        runCatching { closeFocus.requestFocus() }
    }

    val close = { model.promptTvPush = false }
    val wide = LocalLayout.current.width >= 540.dp
    CinemaSheet("扫码推送仓库与资源", close) {
        val qrSection: @Composable () -> Unit = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.size(if (wide) 220.dp else 196.dp).clip(RoundedCornerShape(18.dp)).background(Color.White).padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = qrBitmap
                    when {
                        startupError.isNotBlank() -> Icon(Icons.Outlined.WifiOff, null, Modifier.size(48.dp), tint = palette.error)
                        bmp != null -> Image(bmp.asImageBitmap(), "电视扫码推送二维码", Modifier.fillMaxSize())
                        else -> CircularProgressIndicator()
                    }
                }
                if (hosts.size > 1) {
                    Action("切换网卡 (${hostIndex + 1}/${hosts.size})", Icons.Outlined.SwapHoriz) {
                        hostIndex = (hostIndex + 1) % hosts.size
                    }
                }
            }
        }
        val infoSection: @Composable (Modifier) -> Unit = { mod ->
            Column(mod, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("手机与电视连接同一 Wi-Fi，扫码即可推送：", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "• 推送 TVBox 仓库链接或上传本地 .json / .txt 配置\n• 推送视频直链、RTSP / RTMP、磁力链接或网盘分享",
                    style = typography.bodyMedium,
                    color = palette.onSurfaceVariant
                )
                if (startupError.isNotBlank()) {
                    Text(startupError, color = palette.error, style = typography.bodyMedium)
                } else if (pushUrl.isNotBlank()) {
                    Surface(
                        color = palette.surfaceVariant.copy(.55f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            pushUrl,
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                            style = typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (logs.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("本次推送记录", style = typography.labelLarge, color = palette.primary)
                        logs.forEach { entry ->
                            Text("✓ $entry", style = typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
                    Action("关闭", Icons.Outlined.Close, primary = true, modifier = Modifier.focusRequester(closeFocus), onClick = close)
                }
            }
        }
        if (wide) {
            Row(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.Top
            ) {
                qrSection()
                infoSection(Modifier.weight(1f))
            }
        } else {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                qrSection()
                infoSection(Modifier.fillMaxWidth())
            }
        }
    }
}
