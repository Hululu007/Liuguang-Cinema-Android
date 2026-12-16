package cn.liuguang.cinema.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.*
import kotlin.math.*

private enum class PathChoice(val title: String, val prompt: String) {
    LAN("局域网", "两端连到同一路由器，在电脑上选局域网。"),
    USB("数据线", "接上数据线，打开 USB 网络共享，再在电脑上选共享网络。"),
    RADIO("蓝牙", "先在系统中配对电脑，再选下方的设备。电脑也要打开蓝牙联动。")
}

/** The three paths are different silhouettes even in monochrome. A single pulse travels on a change of state. */
@Composable private fun LinkDiagram(choice: PathChoice, connected: Boolean) {
    val daylight = LocalDaylight.current
    val line = if (connected) LocalPositive.current else daylight.link
    val outline = palette.onSurface
    val animated = LocalGlass.current.dynamic && !LocalLayout.current.reduce
    val pulse = remember { Animatable(1f) }
    LaunchedEffect(choice, connected, animated) {
        if (animated) {
            pulse.snapTo(0f)
            pulse.animateTo(1f, tween(920, easing = LinearOutSlowInEasing))
        } else pulse.snapTo(1f)
    }
    Row(Modifier.fillMaxWidth().height(86.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        Box(Modifier.size(64.dp).glass(CircleShape, Optic.Control, line.copy(.10f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Smartphone, null, Modifier.size(34.dp), tint = outline)
        }
        Box(Modifier.widthIn(max = 148.dp).weight(1f, false).height(64.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val thickness = 1.8.dp.toPx()
                val x = center.x
                val y = center.y
                val distance = 14.dp.toPx()
                val mid = size.width
                fun point(t: Float): Offset = Offset(t * mid, y + when (choice) {
                    PathChoice.USB -> 0f
                    PathChoice.LAN -> distance * sin(t * (PI*2).toFloat()) * .8f
                    PathChoice.RADIO -> distance * sin(t * (PI*4).toFloat()) * .34f
                })
                drawCircle(Brush.radialGradient(listOf(line.copy(.18f),Color.Transparent), center, max(x,y)),max(x,y))
                for (i in 0..63) {
                    if (choice == PathChoice.RADIO && i % 4 == 3) continue
                    val t = i / 64f
                    val travel = (1 - abs(pulse.value - t) * 6f).coerceIn(0f,1f)
                    drawLine(line.copy(.4f + .6f * travel), point(t), point((i+1)/64f),
                        thickness * (1 + travel), StrokeCap.Round)
                }
                for (x0 in listOf(0f,mid)) drawCircle(line,thickness*1.5f,Offset(x0,y))
                if (pulse.value in 0.01f..0.99f) drawCircle(line,thickness*2,point(pulse.value))
                if (connected) drawCircle(line.copy(.36f),22.dp.toPx(),center,style=Stroke(thickness))
            }
            Box(Modifier.size(38.dp).glass(CircleShape,Optic.Control,palette.surface),contentAlignment = Alignment.Center) {
                Icon(when (choice) {
                    PathChoice.LAN -> Icons.Outlined.Wifi
                    PathChoice.USB -> Icons.Outlined.Usb
                    PathChoice.RADIO -> Icons.Outlined.Bluetooth
                },null,Modifier.size(21.dp),tint=line)
            }
        }
        Box(Modifier.size(64.dp).glass(CircleShape, Optic.Control, palette.tertiary.copy(.1f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.DesktopWindows, null, Modifier.size(36.dp), tint = outline)
        }
    }
}

@Composable private fun RouteSelector(path: PathChoice, change: (PathChoice) -> Unit) {
    val day = LocalDaylight.current
    Row(Modifier.fillMaxWidth().clip(glassPill).glass(glassPill,Optic.Rail).padding(4.dp)) {
        for (route in PathChoice.entries) {
            val chosen = route == path
            Box(Modifier.weight(1f).heightIn(min = 48.dp).focusRing(glassPill).clip(glassPill)
                .then(if (chosen) Modifier.glass(glassPill,Optic.Control,day.choice) else Modifier)
                .semantics { selected = chosen }.clickable(role = Role.Tab) { change(route) },
                contentAlignment = Alignment.Center) {
                Text(route.title, style = typography.titleMedium, fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (chosen) day.onChoice else palette.onSurfaceVariant)
            }
        }
    }
}

@Composable private fun PairingTools(
    path: PathChoice, peer: Peer?, enabled: Boolean, connected: Boolean, status: String, model: CinemaModel,
    select: (PathChoice) -> Unit, confirm: (Invitation) -> Unit
) {
    val context = LocalContext.current
    var code by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var radios by remember { mutableStateOf(emptyList<BondedComputer>()) }
    var picked by remember(peer?.pin) { mutableStateOf(peer?.radio.orEmpty()) }
    var radioHint by remember { mutableStateOf("") }
    var requestRadio by remember { mutableStateOf<Invitation?>(null) }
    var searching by remember { mutableStateOf(false) }
    var backup by rememberSaveable(peer?.pin) { mutableStateOf(peer?.radio?.isNotEmpty() == true && peer.preferRadio.not()) }
    val scope = rememberCoroutineScope()
    val needsRadio = path == PathChoice.RADIO || backup
    var allowed by remember { mutableStateOf(BluetoothRoute.permitted(context)) }
    var reload by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (!ok) radioHint = "需要附近设备权限才能连接，也可选择局域网或数据线"
        reload++
    }
    LifecycleResumeEffect(Unit) {
        allowed = BluetoothRoute.permitted(context)
        reload++
        onPauseOrDispose { }
    }
    LaunchedEffect(needsRadio, allowed, reload) {
        if (!needsRadio || !allowed) { radios = emptyList(); return@LaunchedEffect }
        try {
            radios = withContext(Dispatchers.IO) { BluetoothRoute.choices(context) }
            if (radios.none { it.address == picked }) picked = ""
            radioHint = if (radios.isEmpty()) "请先在系统蓝牙设置中配对电脑" else ""
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { radioHint = e.forUser(); radios = emptyList() }
    }
    val device = radios.firstOrNull { it.address == picked }
    fun review(text: String) {
        try {
            val request = Invitation.parse(text)
            code = ""
            if (needsRadio && !request.offersRadio) throw UserProblem("请在电脑上选择蓝牙或开启蓝牙备用，然后刷新配对码")
            if (request.peer.host.isBlank() && path != PathChoice.RADIO) {
                select(PathChoice.RADIO)
                requestRadio = request
                return
            }
            if (needsRadio && device == null) {
                requestRadio = request
                return
            }
            if (needsRadio) confirm(request.withRadio(device!!.address,path == PathChoice.RADIO)) else confirm(request)
        } catch (e: UserProblem) { model.alert(e.forUser()) }
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { it.contents?.let(::review) }
    val setup = peer == null || expanded || !connected
    val current = when {
        status.contains("蓝牙") -> PathChoice.RADIO
        status.contains("数据线") -> PathChoice.USB
        else -> PathChoice.LAN
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Card)
            .padding(start = 16.dp,end = 16.dp,top = 4.dp,bottom = 16.dp)) {
            LinkDiagram(if (setup) path else current, connected)
            Text(peer?.name ?: "连接电脑",style = typography.headlineSmall, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(when {
                status.startsWith("配对未完成") -> status
                !enabled && peer != null -> "联动已关闭，绑定已保留"
                peer == null && (!enabled || status in setOf("已关闭","尚未连接")) -> "手机辅助读取站点，电脑选集播放。绑定一次，下次自动连接。"
                connected -> "已连接 · " + status.substringAfter(" · ", current.title)
                else -> status
            },Modifier.padding(top=4.dp),style=typography.bodyMedium,
                color = if (connected) LocalPositive.current else palette.onSurfaceVariant)
            if (peer != null && connected) TextButton({ expanded = !expanded }, Modifier.align(Alignment.End)) {
                Text(if (expanded) "收起" else "切换连接方式")
            }
        }
        if (setup) {
            RouteSelector(path) {
                if (it != path) {
                    select(it)
                    requestRadio = null
                }
            }
            Crossfade(path, animationSpec = tween(if (LocalLayout.current.reduce) 0 else 160),label = "连接指引") { route ->
                Text(route.prompt, style = typography.bodyMedium, color = palette.onSurfaceVariant)
            }
            if (path == PathChoice.USB) {
                Action("打开网络设置", Icons.Outlined.Usb) {
                    runCatching { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
                        .onFailure { model.alert("请在系统设置中查找 USB 网络共享") }
                }
            }
            if (path != PathChoice.RADIO) {
                Toggle("蓝牙备用","网络断开时尝试蓝牙，两端都需开启",backup) {
                    backup = it
                    requestRadio = null
                }
            }
            if (needsRadio) {
                if (radioHint.isNotEmpty()) Text(radioHint, style=typography.bodySmall,color=palette.onSurfaceVariant)
                if (!allowed && Build.VERSION.SDK_INT >= 31)
                    Action("允许连接已配对的设备",Icons.Outlined.Bluetooth) { ask.launch(Manifest.permission.BLUETOOTH_CONNECT) }
                if (radios.isNotEmpty()) {
                    Panel {
                        for (computer in radios) {
                            val chosen = computer == device
                            Entry(computer.name, "已配对  ·  " + computer.address.takeLast(5),
                                if (chosen) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked) {
                                picked = computer.address
                            }
                        }
                    }
                }
                Row {
                    TextButton({
                        runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                            .onFailure { model.alert("请在系统设置中打开蓝牙") }
                    }) { Text("蓝牙设置") }
                    if (allowed) TextButton({ reload++ }) { Text("刷新列表") }
                }
            }
            val canNetwork = path == PathChoice.RADIO ||
                localAccess("局域网和 USB 网络共享都需要本地网络权限。也可以选择蓝牙。") {
                    if (enabled && peer != null) model.work { LinkService.retry(context) }
                }
            val canPair = (!needsRadio || device != null) && canNetwork
            if (peer == null) {
                Text("电脑打开「设置 → 片源 → 站点解析深度联动」，在这里扫码。", style = typography.bodySmall,
                    color = palette.onSurfaceVariant)
                val scanned = requestRadio
                Action(if (scanned != null) "核对电脑" else "扫描电脑配对码", Icons.Outlined.QrCodeScanner, true,
                    canPair, Modifier.fillMaxWidth()) {
                    if (scanned != null && device != null) {
                        confirm(scanned.withRadio(device.address,path == PathChoice.RADIO))
                        requestRadio = null
                    } else scanner.launch(scanOptions("扫描站点联动二维码"))
                }
                TextButton({ manual = !manual; requestRadio = null }) { Text(if (manual) "收起配对串" else "改用配对串") }
                if (manual) {
                    OutlinedTextField(code, { code = it.take(768) }, Modifier.fillMaxWidth(), shape = radius, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), label = { Text("电脑端配对串") },
                        trailingIcon = { if (code.isEmpty()) PasteButton(768) { code = it } })
                    Action("核对电脑", enabled = code.isNotBlank() && canPair) { review(code) }
                }
            } else {
                Action(if (searching) "正在查找电脑…" else if (enabled) "按此方式重连" else "开启并连接",
                    Icons.Outlined.Refresh, true, !searching && canPair, Modifier.fillMaxWidth()) {
                    scope.launch {
                        searching = true
                        try {
                            val host = if (peer.host.isEmpty() && path != PathChoice.RADIO) {
                                withContext(Dispatchers.IO) { LinkClient.discover(peer) } ?: throw UserProblem("请在电脑上选择对应网络并打开联动，再试一次")
                            } else peer.host
                            val target = peer.copy(host = host, usb = path == PathChoice.USB || path == PathChoice.RADIO && peer.usb,
                                preferRadio = path == PathChoice.RADIO, radio = if (needsRadio) device!!.address else "")
                            if (Peer.read(model.store.json("link.peer"))?.key != peer.key) return@launch
                            model.store.put("link.enabled",true)
                            LinkService.retry(context, target)
                            expanded = false
                        } catch (ex: CancellationException) { throw ex }
                        catch (ex: Exception) { model.alert(ex.forUser()) }
                        finally { searching = false }
                    }
                }
            }
        }
    }
}

@Composable fun LinkGuide(model: CinemaModel) {
    val context = LocalContext.current
    val store = model.store
    val revision by store.revision.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val status by LinkService.status.collectAsState()
    val syncStatus by LinkService.syncStatus.collectAsState()
    val mask = remember(revision) { store.string("link.scopes").toIntOrNull() ?: 0 }
    val enabled = remember(revision) { store.flag("link.enabled") }
    val peer = remember(revision) { Peer.read(store.json("link.peer")) }
    val repositories by model.catalog.entries.collectAsState()
    val sites = remember(generation, repositories, revision) { model.catalog.sites().filter(model.catalog::authorized) }
    var pending by remember { mutableStateOf<Invitation?>(null) }
    var forget by remember { mutableStateOf(false) }
    var path by rememberSaveable(peer?.pin) { mutableStateOf(when {
        peer?.preferRadio == true -> PathChoice.RADIO
        peer?.usb == true -> PathChoice.USB
        else -> PathChoice.LAN
    }) }
    var showScope by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) model.alert("可在系统设置中开启常驻通知，随时查看和停止连接")
    }
    fun notifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    val connected = enabled && peer != null && status.startsWith("已连接")
    val controls: @Composable () -> Unit = {
        PairingTools(path,peer,enabled,connected,status,model,{path = it},{pending = it})
    }
    fun LazyListScope.syncControls() {
        item {
            Section("双向同步", action = if (connected && mask != 0) "立即同步" else "") { store.syncChanges.value++ }
            Text(if (peer == null) "只同步双方开启的项目。账号、密码和本地文件留在本机。" else syncStatus,
                Modifier.padding(bottom = 10.dp), style = typography.bodySmall,color = palette.onSurfaceVariant)
            Panel {
                listOf(
                    Triple(REPOS, "仓库", "补齐公共订阅，保留本机仓库和授权"),
                    Triple(HISTORY, "播放记录", if (store.flag("private")) "无痕模式下暂停同步" else "按最近观看时间合并分集与进度"),
                    Triple(FAVORITES, "收藏", "合并点播收藏，删除只影响本机"),
                    Triple(PREFERENCES, "通用偏好", "主题、字号、动效、连播、续播、防息屏与自适应码率")
                ).forEach { (bit, label, hint) ->
                    Toggle(label, hint, mask and bit != 0) { checked ->
                        val latest = store.string("link.scopes").toIntOrNull() ?: 0
                        store.put("link.scopes", if (checked) latest or bit else latest and bit.inv())
                    }
                }
            }
        }
        item {
            Section("允许读取的站点", action = if (showScope) "收起" else "管理") { showScope = !showScope }
            val count = remember(generation,repositories) { model.catalog.sharedSites().size }
            Text("已允许 $count 个站点。搜索词会发送到对应站点，只向绑定的电脑返回目录和媒体信息。",
                style = typography.bodySmall, color = palette.onSurfaceVariant)
            if (sites.isEmpty()) Hint("还没有可共享的站点。", "管理片源") { model.go(Screen.Sources) }
        }
        if (showScope) items(sites) { site ->
            Toggle(site.name, site.source.label(), store.flag("share." + site.hash,true)) { model.catalog.share(site,it) }
        }
        if (peer != null) item {
            TextButton({forget = true}) { Text("解除与此电脑的绑定",color=palette.onSurfaceVariant) }
        }
    }
    val layout = LocalLayout.current
    Column(Modifier.fillMaxSize()) {
        Head(if (layout.width.value / LocalDensity.current.fontScale < 360f) "站点联动" else "站点解析深度联动", { model.back() }) {
            Switch(enabled, { value ->
                if (!value) { LinkService.stop(context); pending = null }
                else {
                    store.put("link.enabled",true)
                    notifyPermission()
                    model.work { LinkService.resume(context) }
                }
            }, Modifier.semantics { contentDescription = "允许辅助电脑读取" })
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 750.dp
            Row(Modifier.fillMaxSize().padding(horizontal = layout.edge), horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
                if (wide) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom=18.dp)) { controls() }
                LazyColumn(Modifier.weight(1f),contentPadding = PaddingValues(bottom=22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!wide) item { controls() }
                    syncControls()
                }
            }
        }
    }
    pending?.let { request ->
        val target = request.peer
        val via = when {
            target.preferRadio -> "蓝牙 · " + target.radio.takeLast(5)
            target.usb -> "数据线 · " + target.host
            else -> "局域网 · " + target.host
        }
        Confirm("绑定 ${target.name}？", "$via\n\n请核对电脑上的证书指纹\n${target.pin.chunked(8).joinToString(" ")}\n\n确认后开启联动。这台电脑可查询已允许的站点，并同步双方开启的项目。",
            "确认绑定", { pending = null }) {
            pending = null
            if (!request.peer.preferRadio && !LocalNetwork.allowed(context)) {
                model.alert("请先允许访问局域网，或改用蓝牙")
                return@Confirm
            }
            model.work { LinkService.connect(context,request) }
            notifyPermission()
        }
    }
    if (forget) Confirm("解除绑定","电脑将无法再读取手机目录。下次连接需要重新扫码。","解除绑定",{forget = false}) {
        LinkService.stop(context,true)
        forget = false
    }
}
