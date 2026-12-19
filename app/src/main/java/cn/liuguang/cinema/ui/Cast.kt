package cn.liuguang.cinema.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.*

@Composable fun Cast(model: CinemaModel) {
    FormPage(model,Screen.Cast.title) { CastDevices(model) }
}

/** The player embeds these controls in its own drawer so the decoder, timeline
 * and navigation stack survive selection and permission prompts. */
@Composable internal fun ColumnScope.CastDevices(model: CinemaModel, close: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service by PlaybackService.instance.collectAsState()
    val play = service?.current
    val media = play?.episode?.url?.takeIf { it.web() && play.headers.isEmpty() && play.cacheId.isEmpty() && !play.film.site.startsWith("ephemeral:") && !play.film.site.startsWith("server:") }
    var link by remember(play?.episode?.url,media) { mutableStateOf(media.orEmpty()) }
    var code by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var target by remember { mutableStateOf<Renderer?>(null) }
    var sending by remember { mutableStateOf<Renderer?>(null) }
    var devices by remember { mutableStateOf<List<Renderer>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    val receiver = model.receiver
    var role by remember { mutableIntStateOf(if (receiver.connecting || play?.cast != null) 1 else 0) }
    var manual by remember { mutableStateOf(false) }
    DisposableEffect(receiver) { onDispose { if (receiver.connecting) receiver.cancel() } }
    val camera = rememberCameraAccess()
    val bannerOrigin = rememberScanAnchor()
    val computerOrigin = rememberScanAnchor()
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.trim()?.let { value ->
            val sender = Casting.address(value)
            if (sender == null) status = "这不是流光影院的投屏二维码"
            else {
                code = value; role = if (sender) 0 else 1
                status = ""
                confirm = if (!sender) "native" else if (link.web()) "send" else "web"
            }
        }
    }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block() } catch (ex: Exception) { if (ex !is CancellationException) status = ex.forUser() }
            finally { busy = false }
        }
    }
    val active = play?.cast != null
    if (!active) Tags(listOf("发送到设备","接收电脑投屏"), role) {
        if (!receiver.connecting && !busy && role != it) {
            role = it; code = ""; manual = false; status = ""; receiver.clearMessage()
        }
    }
    if (active) {
        Panel {
            Entry("正在接收电脑投屏",play.title,Icons.Outlined.CastConnected) { if (close == null) model.go(Screen.Player) else close() }
            Entry("断开投屏","结束手机播放，将控制交还电脑",Icons.Outlined.Close) { receiver.cancel() }
        }
        return
    }
    if (!localAccess("投屏需要在当前网络中查找并连接电脑或电视。")) return
    if (busy || receiver.connecting) LinearProgressIndicator(Modifier.fillMaxWidth())
    val ready = !busy && !receiver.connecting
    val info = status.ifBlank { receiver.status }
    if (info.isNotEmpty()) Text(info,color = palette.secondary)
    if (receiver.connecting) Action("取消连接") { receiver.cancel() }
    CastBanner(role == 0,ready,bannerOrigin) { camera {
        runCatching { scan.openScanner("扫描电脑投屏二维码",bannerOrigin) }
            .onFailure { model.alert("未能打开相机，请检查相机是否可用") }
    } }
    if (!manual && code.isEmpty()) {
        TextButton({ manual = true },Modifier.align(Alignment.CenterHorizontally),enabled = ready) {
            Icon(Icons.Outlined.Link,null,Modifier.size(18.dp))
            Text("  改用电脑投屏链接")
        }
    } else {
        Field("电脑投屏链接",code,secret = true,paste = true) { code = it.trim() }
        val valid = Casting.address(code) == (role == 0)
        Buttons {
            if (role == 1) Action("在手机播放",Icons.Outlined.PlayArrow,true,ready && valid) { confirm = "native" }
            else if (link.isNotBlank()) Action("发送直链",Icons.AutoMirrored.Outlined.Send,true,ready && valid && link.web()) { confirm = "send" }
            Action(if (role == 0) "从网页发送" else "使用浏览器",enabled = ready && valid) { confirm = "web" }
        }
    }
    if (role == 0) {
        Section("附近的电视与音箱")
        if (media != null && link == media) Text("正在播放 · ${play.title}",style = typography.bodyMedium)
        if (play != null && media == null)
            Text("当前媒体来自本机、离线缓存或需要专用请求头。可从上方扫码入口发送文件。", style = typography.bodySmall)
        Field("待发送的媒体直链",link,secret = true,limit = 8192,paste = true) { link = it.trim() }
        Action(if (busy) "搜索中…" else "搜索 DLNA 设备",Icons.Outlined.Cast,false,!busy) { action {
            devices = Casting.search()
            status = if (devices.isEmpty()) "未发现设备，请确认同一局域网并开启接收，或使用电脑扫码。" else "发现 ${devices.size} 台接收设备"
        } }
        devices.forEach { device ->
            Panel { Entry(device.name,device.endpoint.label(),Icons.Outlined.Tv) {
                if (link.web()) sending = device else status = "请先填写可播放的媒体链接"
            } }
        }
        target?.let { peer ->
            Section("控制 ${peer.name}")
            Buttons {
                listOf("Play" to "播放","Pause" to "暂停","Stop" to "结束").forEach { (cmd,title) ->
                    Action(title,enabled = !busy) { action {
                        Casting.control(peer,cmd); status = "已发送$title 指令"
                        if (cmd == "Stop") target = null
                    } }
                }
                if (media == link && play?.live == false) Action("同步进度") { action {
                    Casting.control(peer,"Seek",position = service?.player?.currentPosition ?: 0L)
                    status = "已发送当前播放位置"
                } }
            }
        }
    }
    if (role == 1) Panel {
        Entry("在电脑的播放器里点「投屏」","选择「扫码播放」，用手机扫描出现的二维码。",Icons.Outlined.LaptopWindows,computerOrigin) {
            if (ready) camera {
                runCatching { scan.openScanner("扫描电脑投屏二维码",computerOrigin) }
                    .onFailure { model.alert("未能打开相机，请检查相机是否可用") }
            }
        }
        HorizontalDivider(color = palette.outlineVariant.copy(.45f),modifier = Modifier.padding(horizontal = 12.dp))
        Row(Modifier.padding(15.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.Outlined.Sync,null,Modifier.size(32.dp),tint = palette.secondary)
            Text("确认后在手机播放。两边都能暂停和定位，手机退出播放后自动断开。",style = typography.bodyMedium)
        }
    }
    Hint("只在可信的局域网内投屏。需要同步仓库和观看记录？","站点解析深度联动") { close?.invoke(); model.go(Screen.Link) }
    sending?.let { peer ->
        Confirm("发送给 ${peer.name}？","接收设备将获得完整的媒体链接，可能包含访问参数。","发送",{ sending = null }) {
            sending = null
            action {
                Casting.control(peer,"SetAVTransportURI",link)
                target = peer
                status = "已提交到 ${peer.name}，如有提示请在对端确认。"
                Casting.control(peer,"Play")
            }
        }
    }
    if (confirm.isNotEmpty()) {
        val copy = when (confirm) {
            "native" -> "此电脑可在投屏期间切换视频、暂停和定位。局域网投屏为明文传输，仅连接信任的电脑。"
            "web" -> "将在系统浏览器中打开此电脑的本地投屏页。"
            else -> "电脑将获得完整媒体链接，请确认来源可分享。"
        }
        Confirm("连接 ${code.label()}？",copy,if (confirm == "native") "在手机播放" else "连接",{ confirm = "" }) {
            when (confirm) {
                "native" -> { status = ""; receiver.join(code) }
                "web" -> launchBrowser(context,model,code)
                else -> {
                    val endpoint = code; val address = link
                    action { Casting.offer(endpoint,address); status = "已发送，请在电脑上确认播放" }
                }
            }
            confirm = ""
        }
    }
}

@Composable private fun CastBanner(send: Boolean, enabled: Boolean, origin: ScanAnchor?, scan: () -> Unit) {
    val light = LocalDaylight.current
    val large = LocalLayout.current.width >= 372.dp && LocalDensity.current.fontScale <= 1.25f
    val moving = LocalGlass.current.dynamic && !LocalLayout.current.reduce
    val phase = remember { Animatable(1f) }
    LaunchedEffect(send,moving) {
        if (moving) { phase.snapTo(0f); phase.animateTo(1f,tween(500)) } else phase.snapTo(1f)
    }
    Row(Modifier.fillMaxWidth().clip(radius)
        .background(Brush.linearGradient(listOf(ink,Color(0xff103549),ink)))
        .clickable(enabled = enabled,role = Role.Button,onClick = scan).padding(18.dp),verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(if (send) "在电脑上看" else "在手机上看",color = pearl,fontWeight = FontWeight.Bold,style = typography.titleLarge)
            Text(if (send) "电脑打开「投屏接收」，扫码发送视频、音乐或链接。" else "扫描电脑播放页的二维码，从当前进度继续。",color = pearl.copy(.86f),style = typography.bodyMedium)
            Row(Modifier.padding(top = 4.dp).glass(glassPill,Optic.Cinema,light.action)
                .padding(horizontal = 16.dp,vertical = 9.dp),verticalAlignment = Alignment.CenterVertically) {
                ScanSourceIcon(origin,Icons.Outlined.QrCodeScanner,null,Modifier.size(19.dp),tint = light.onAction)
                Text(if (send) "  扫码发送" else "  扫码接收",color = light.onAction,style = typography.labelLarge)
            }
        }
        if (large) Box(Modifier.width(132.dp).height(121.dp)) {
            Box(Modifier.matchParentSize().background(Brush.radialGradient(listOf(light.tint.copy(.35f),Color.Transparent))))
            Box(Modifier.align(Alignment.CenterEnd).offset(y = (-9).dp).size(111.dp,69.dp)
                .clip(controlRadius).background(ink).border(2.dp,pearl.copy(.8f),controlRadius).padding(3.dp)) {
                Backdrop(light.landing,Modifier.matchParentSize().clip(RoundedCornerShape(9.dp)),Alignment.CenterEnd)
                if (send) Icon(Icons.Outlined.PlayArrow,null,Modifier.align(Alignment.Center).glass(glassPill,Optic.Cinema,ink.copy(.5f)).padding(3.dp),tint = pearl)
            }
            Box(Modifier.align(Alignment.BottomStart).offset(x = 8.dp).size(47.dp,88.dp)
                .graphicsLayer { translationX = (1f-phase.value)*if (send) -14.dp.toPx() else 14.dp.toPx() }
                .clip(controlRadius).background(ink).border(2.dp,pearl,controlRadius).padding(3.dp)) {
                Backdrop(light.landing,Modifier.matchParentSize().clip(RoundedCornerShape(8.dp)),Alignment.CenterEnd)
                if (!send) Icon(Icons.Outlined.PlayArrow,null,Modifier.align(Alignment.Center).glass(glassPill,Optic.Cinema,ink.copy(.5f)).padding(3.dp),tint = pearl)
            }
            Icon(if (send) Icons.Outlined.NorthEast else Icons.Outlined.SouthWest,null,
                Modifier.align(Alignment.BottomCenter).offset(14.dp,(-5).dp).size(25.dp),tint = light.action)
        }
    }
}
