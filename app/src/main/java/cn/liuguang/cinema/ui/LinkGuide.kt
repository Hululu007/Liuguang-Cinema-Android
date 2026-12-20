package cn.liuguang.cinema.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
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
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.*
import kotlin.math.*

private typealias PathChoice = LinkPath
internal fun matchPairedComputer(expected: String, radios: List<BondedComputer>, singleFallback: Boolean = false): BondedComputer? {
    if (radios.isEmpty()) return null
    fun clean(value: String) = value.lowercase().filter { it.isLetterOrDigit() }
    val target = clean(expected)
    if (target.isNotEmpty()) {
        radios.firstOrNull { clean(it.name) == target }?.let { return it }
        val partial = radios.filter {
            val name = clean(it.name)
            name.isNotEmpty() && (name.contains(target) || target.contains(name))
        }
        if (partial.size == 1) return partial.single()
    }
    return if (singleFallback) radios.singleOrNull() else null
}
private val LinkPath.prompt get() = when (this) {
    LinkPath.LAN -> "两端连接同一路由器，在电脑选择「局域网」。"
    LinkPath.USB -> "连接数据线，电脑选择「数据线」。首次打开手机 USB 调试，只授权你信任的电脑。"
    LinkPath.RADIO -> "电脑选择「蓝牙」，在系统蓝牙设置配对后选中这台电脑。"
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
    Row(Modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Rail).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (route in PathChoice.entries) {
            val chosen = route == path
            val icon = when (route) {
                PathChoice.LAN -> Icons.Outlined.Wifi
                PathChoice.USB -> Icons.Outlined.Usb
                PathChoice.RADIO -> Icons.Outlined.Bluetooth
            }
            val sub = when (route) {
                PathChoice.LAN -> "同网极速"
                PathChoice.USB -> "免配直连"
                PathChoice.RADIO -> "独立通道"
            }
            val tint = if (chosen) day.onChoice else palette.onSurfaceVariant
            Column(Modifier.weight(1f).heightIn(min = 56.dp).focusRing(radius).clip(radius)
                .then(if (chosen) Modifier.glass(radius,Optic.Control,day.choice) else Modifier)
                .semantics { selected = chosen }.clickable(role = Role.Tab) { change(route) }
                .padding(vertical = 7.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(icon, null, Modifier.size(16.dp), tint = tint)
                    Text(route.title, style = typography.titleSmall,
                        fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium, color = tint, maxLines = 1)
                }
                Text(sub, style = typography.labelSmall, color = tint.copy(if (chosen) .86f else .70f), maxLines = 1)
            }
        }
    }
}

@Composable internal fun LocalEntryPrompt(model: CinemaModel, entries: LinkedLocalEntry) {
    val local by entries.pending.collectAsState()
    val activity = LocalActivity.current
    local?.let { item ->
        Hint("电脑请求查看「"+item.site+"」的「"+item.title+"」。查看后仍需你在手机确认，原生窗口和输入内容只留在手机。","查看本站操作") {
            val active = DirectoryForeground.available() && activity?.isInPictureInPictureMode == false &&
                model.ready && model.spiderAction == null && model.managingSite == null && model.biliVerification == null
            val opened = entries.take(item,active) { request ->
                if (model.catalog.find(request.site.hash) !== request.site) false
                else {
                    model.openSpiderAction(request.site,request.title,request.payload)
                    true
                }
            }
            if (!opened) model.alert(if (active) "请求已过期，请在电脑重新打开本站" else "请回到手机前台并先关闭其他操作")
        }
        TextButton({ entries.decline(item) }) { Text("拒绝本次接力") }
    }
}

@Composable private fun PairingTools(
    path: PathChoice, peer: Peer?, enabled: Boolean, connected: Boolean, status: String, model: CinemaModel,
    select: (PathChoice) -> Unit, confirm: (Invitation) -> Unit
) {
    val context = LocalContext.current
    val guide = rememberPermissionGuide(path)
    val camera = rememberCameraAccess()
    val scanOrigin = rememberScanAnchor()
    var code by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var radios by remember { mutableStateOf(emptyList<BondedComputer>()) }
    var picked by remember(peer?.pin) { mutableStateOf(peer?.radio.orEmpty()) }
    var radioHint by remember { mutableStateOf("") }
    var requestRadio by remember { mutableStateOf<Invitation?>(null) }
    var searching by remember { mutableStateOf(false) }
    var backup by rememberSaveable(peer?.pin) { mutableStateOf(peer?.standby == true) }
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
    // Keep the scanned invitation in memory while the user grants Nearby devices or pairs in Settings.
    LaunchedEffect(requestRadio) {
        val waiting=requestRadio ?: return@LaunchedEffect
        delay(120_000)
        if (requestRadio===waiting) {
            requestRadio=null
            model.alert("配对码已过期，请在电脑刷新")
        }
    }
    LaunchedEffect(radios,requestRadio) {
        val expected=requestRadio?.peer?.name ?: peer?.name ?: return@LaunchedEffect
        val bt = requestRadio?.peer?.path==PathChoice.RADIO || requestRadio==null && path==PathChoice.RADIO ||
            requestRadio!=null && (backup || path==PathChoice.RADIO)
        val match=matchPairedComputer(expected,radios,singleFallback = bt)
        if (match!=null && (picked.isEmpty() || requestRadio!=null || path==PathChoice.RADIO && picked.isEmpty()))
            picked=match.address
    }
    val device = radios.firstOrNull { it.address == picked }
    fun review(text: String) {
        try {
            val request = Invitation.parse(text)
            code = ""
            val target=if (path==PathChoice.RADIO && request.offersRadio) LinkPath.RADIO else request.peer.path
            val fallback=target!=LinkPath.RADIO && backup && request.offersRadio
            backup=fallback
            select(target)
            val bt=target==LinkPath.RADIO || fallback
            val ready=target!=LinkPath.LAN || LocalNetwork.allowed(context)
            val known=matchPairedComputer(request.peer.name, radios, singleFallback = bt)
                ?: device?.takeIf { target==path }
            if (!ready || bt && known==null) {
                requestRadio=request
                if (bt && known!=null) picked=known.address
                return
            }
            requestRadio=null
            confirm(if (bt) request.withRadio(known!!.address,target==LinkPath.RADIO) else request)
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
            if (peer != null && connected) {
                LocalEntryPrompt(model,LinkService.localEntry)
                val review = LinkService.review
                val pendingReview by review.pending.collectAsState()
                pendingReview?.let { item ->
                    Hint("电脑请求的内容需要在此手机完成 B 站验证。验证后请在电脑重试，账号和验证凭据留在手机上。","前往验证") {
                        if (!review.current(item)) {
                            review.remove(item)
                            model.alert("请求已过期，请在电脑重新发起")
                        } else model.startBiliVerification(item.query,item.video,
                            valid={ review.current(item) },changes=review.pending) {
                            review.remove(item)
                            model.alert("验证已通过，请在电脑重试原操作")
                        }
                    }
                }
                val sharedCount = remember(model.catalog.generation.collectAsState().value) { model.catalog.sharedSites().size }
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.clip(glassPill).background(LocalPositive.current.copy(alpha = 0.14f))
                            .padding(horizontal = 9.dp, vertical = 4.dp)) {
                            Text("${current.title}已连通 · $sharedCount 站就绪", style = typography.labelSmall,
                                color = LocalPositive.current, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    TextButton({ expanded = !expanded }) {
                        Text(if (expanded) "收起" else "切换连接方式")
                    }
                }
            }
        }
        if (setup) {
            RouteSelector(path) {
                if (it != path) {
                    select(it)
                    requestRadio = null
                }
            }
            JoinedPages(path,PathChoice.entries,Modifier.fillMaxWidth().animateContentSize(
                tween(if (LocalLayout.current.reduce) 0 else 150,easing=panelEase)),wrap=true) { route ->
                Text(route.prompt, style = typography.bodyMedium, color = palette.onSurfaceVariant)
            }
            if (path == PathChoice.USB) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    TextButton({
                        guide.explain(PermissionUse.Developer, settings = true) {
                            runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                                .onFailure { model.alert("在设置中搜索开发者选项，打开 USB 调试") }
                        }
                    }) { Text("开发者选项") }
                    Text("无需共享网络",style=typography.bodySmall,color=palette.onSurfaceVariant)
                }
            }
            if (path != PathChoice.RADIO) {
                Toggle("蓝牙备用","断开时自动切换，两端均需开启",backup) {
                    backup = it
                    if (it && requestRadio?.offersRadio==false) requestRadio = null
                }
            }
            if (needsRadio) {
                if (radioHint.isNotEmpty()) Text(radioHint, style=typography.bodySmall,color=palette.onSurfaceVariant)
                if (!allowed && Build.VERSION.SDK_INT >= 31)
                    Action("允许连接已配对的设备",Icons.Outlined.Bluetooth) {
                        guide.explain(PermissionUse.Nearby) {
                            runCatching { ask.launch(Manifest.permission.BLUETOOTH_CONNECT) }
                                .onFailure { radioHint = "请在系统设置中检查附近设备权限" }
                        }
                    }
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
                        guide.explain(PermissionUse.Nearby, settings = true) {
                            runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                                .onFailure { model.alert("请在系统设置中打开蓝牙") }
                        }
                    }) { Text("蓝牙设置") }
                    if (allowed) TextButton({ reload++ }) { Text("刷新列表") }
                }
            }
            val canNetwork = path != PathChoice.LAN ||
                localAccess("通过局域网连接需要本地网络权限，可改用数据线或蓝牙。") {
                    if (enabled && peer != null) model.work { LinkService.retry(context) }
                }
            val canPair = (!needsRadio || device != null) && canNetwork
            if (peer == null) {
                Text("电脑打开「设置 → 片源 → 站点解析深度联动」，在这里扫码。", style = typography.bodySmall,
                    color = palette.onSurfaceVariant)
                val scanned=requestRadio
                if (scanned!=null) {
                    Text("已识别 · "+scanned.peer.name,style=typography.titleMedium)
                    if (!canPair && needsRadio) Text("请选择已配对的电脑，选择后无需重扫。",style=typography.bodySmall)
                }
                Action(if (scanned!=null) "核对电脑" else "扫描电脑配对码",Icons.Outlined.QrCodeScanner,true,
                    scanned==null || canPair,Modifier.fillMaxWidth(),if (scanned == null) scanOrigin else null) {
                    if (scanned!=null) {
                        confirm(if (needsRadio) scanned.withRadio(device!!.address,path==PathChoice.RADIO) else scanned)
                        requestRadio=null
                    } else camera {
                        runCatching { scanner.openScanner("扫描站点联动二维码",scanOrigin) }
                            .onFailure { model.alert("无法打开相机，可改用配对串") }
                    }
                }
                if (scanned!=null) TextButton({requestRadio=null}) { Text("换一个配对码") }
                TextButton({ manual = !manual; requestRadio = null }) { Text(if (manual) "收起配对串" else "改用配对串") }
                if (manual) {
                    OutlinedTextField(code, { code = it.take(768) }, Modifier.fillMaxWidth(), shape = radius, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), label = { Text("电脑端配对串") },
                        trailingIcon = if (code.isEmpty()) null else ({ Tool(Icons.Outlined.Close, "清除") { code = "" } }))
                    Action("核对电脑", enabled = code.isNotBlank()) { review(code) }
                }
            } else {
                Action(if (searching) "正在查找电脑…" else if (enabled) "按此方式重连" else "开启并连接",
                    Icons.Outlined.Refresh, true, !searching && canPair, Modifier.fillMaxWidth()) {
                    scope.launch {
                        searching = true
                        try {
                            val host = if (peer.host.isEmpty() && path == PathChoice.LAN) {
                                withContext(Dispatchers.IO) { LinkClient.discover(peer) } ?: throw UserProblem("请在电脑上选择对应网络并打开联动，再试一次")
                            } else peer.host
                            val target=peer.copy(host=host,path=path,standby=path!=PathChoice.RADIO && backup,
                                radio=if (needsRadio) device!!.address else peer.radio)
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
    val activeScopes by LinkService.activeSyncScopes.collectAsState()
    val syncOptions = remember(revision) { DeviceSync.selected(store) }
    val mask = syncOptions.scopes
    val enabled = remember(revision) { store.flag("link.enabled") }
    val peer = remember(revision) { Peer.read(store.json("link.peer")) }
    var proposed by remember(peer?.pin, syncOptions) { mutableStateOf<SyncDirection?>(null) }
    val repositories by model.catalog.entries.collectAsState()
    val sites = remember(generation, repositories, revision) { model.catalog.sites().filter(model.catalog::authorized) }
    var pending by remember { mutableStateOf<Invitation?>(null) }
    var forget by remember { mutableStateOf(false) }
    var path by rememberSaveable(peer?.pin) { mutableStateOf(peer?.path ?: PathChoice.LAN) }
    var showScope by rememberSaveable { mutableStateOf(false) }
    val guide = rememberPermissionGuide()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) model.alert("可在系统设置中开启常驻通知，随时查看和停止连接")
    }
    fun notifyPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            !cn.liuguang.cinema.platform.SystemIntegration.notificationPermissionGranted(context)) guide.explain(PermissionUse.Link) {
            runCatching { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                .onFailure { model.alert("可在系统设置中开启联动通知") }
        }
    }
    val connected = enabled && peer != null && status.startsWith("已连接")
    val controls: @Composable () -> Unit = {
        PairingTools(path,peer,enabled,connected,status,model,{path = it},{pending = it})
    }
    fun LazyListScope.syncControls() {
        item {
            Section("数据同步", action = if (connected && activeScopes != 0) "立即同步" else "") { LinkService.requestSync() }
            Text(if (peer == null) "账号、密码和本地文件留在本机。" else syncStatus,
                Modifier.padding(bottom = 10.dp), style = typography.bodySmall,color = palette.onSurfaceVariant)
            Panel {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                    val directions = SyncDirection.choices
                    ChoiceRow("本机允许的同步方向", directions.map { it.title }, directions.indexOf(syncOptions.direction)) { index ->
                        val target = directions[index]
                        if (mask == 0) DeviceSync.update(store) { it.copy(direction = target) } else proposed = target
                    }
                    Text(syncOptions.direction.hint + "只按两端共同允许的方向和类别同步。偏好逐项保留较新的值。站点读取和解析不受影响。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                }
                listOf(
                    Triple(REPOS, "仓库", "分批补齐公共叶子订阅；集合入口需分别导入，保留本机授权"),
                    Triple(HISTORY, "播放记录", if (store.flag("private")) "无痕模式下暂停同步" else "播放或打开记录时自动同步分集和进度，不改变正在播放的位置"),
                    Triple(FAVORITES, "收藏", "合并点播收藏，删除只影响本机"),
                    Triple(PREFERENCES, "通用偏好", "外观、搜索、播放、字幕、弹幕与屏蔽规则、片头片尾和选集顺序。账号、权限与本机路径不会传输")
                ).forEach { (bit, label, hint) ->
                    Toggle(label, hint, mask and bit != 0) { checked ->
                        DeviceSync.update(store) { it.copy(scopes = if (checked) it.scopes or bit else it.scopes and bit.inv()) }
                    }
                }
            }
        }
        item {
            Section("允许读取的站点", action = if (showScope) "收起" else "管理") { showScope = !showScope }
            val count = remember(generation,repositories) { model.catalog.sharedSites().size }
            Text("已允许 $count 个站点。搜索词会发送到对应站点，只向绑定的电脑返回目录和媒体信息。",
                style = typography.bodySmall, color = palette.onSurfaceVariant)
            if (count == 0 && repositories.isNotEmpty()) Text(
                "设备配对成功不代表站点已就绪。请先在手机打开对应站点，按提示审查目录组件，再允许共享；电脑需使用同一订阅与配置。",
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
        val navPad = phoneBottom.asPaddingValues().calculateBottomPadding()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 750.dp
            Row(Modifier.fillMaxSize().padding(horizontal = layout.edge), horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
                if (wide) FeedColumn(Modifier.weight(1f),inside=Modifier.padding(bottom = navPad + 20.dp),
                    enabled=model.screen == Screen.Link) { controls() }
                FeedList(Modifier.weight(1f),enabled=model.screen == Screen.Link,bottom=navPad + 12.dp,
                    contentPadding = PaddingValues(bottom = navPad + 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!wide) item { controls() }
                    syncControls()
                }
            }
        }
    }
    proposed?.let { target ->
        Confirm("改为「${target.title}」？", "当前为「${syncOptions.direction.title}」。应用后，${target.hint}连接会自动重新协商。",
            "应用方向", { proposed = null }) {
            proposed = null
            DeviceSync.update(store) { it.copy(direction = target) }
        }
    }
    pending?.let { request ->
        val target = request.peer
        val via = when (target.path) {
            LinkPath.RADIO -> "蓝牙 · " + target.radio.takeLast(5)
            LinkPath.USB -> "数据线 · USB 直连"
            else -> "局域网 · " + target.host
        }
        val sharing = if (mask == 0) "未开启数据同步。" else buildString {
            append("本机允许「${syncOptions.direction.title}」，仅同步双方共同开启的项目。")
            if (mask and HISTORY != 0) append("将自动同步播放记录和进度。无痕期间暂停，可在数据同步中关闭。")
        }
        Confirm("绑定 ${target.name}？", "$via\n\n请核对电脑上的证书指纹\n${target.pin.chunked(8).joinToString(" ")}\n\n确认后这台电脑可查询已允许的站点。$sharing",
            "确认绑定", { pending = null }) {
            pending = null
            if (request.peer.path==LinkPath.LAN && !LocalNetwork.allowed(context)) {
                model.alert("请先允许访问局域网，或改用数据线、蓝牙")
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
