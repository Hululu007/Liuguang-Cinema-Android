package cn.liuguang.cinema.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AddToHomeScreen
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.LocalFiles
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.FocusPayload
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.SystemIntegration

/** System permission center and HyperOS / Android adaptation dashboard. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SystemAdapt(model: CinemaModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tv=LocalLayout.current.tv
    var restricted by remember { mutableStateOf(emptySet<String>()) }
    var refresh by remember { mutableIntStateOf(0) }
    val previewPct by FocusIslandNotifier.previewProgress.collectAsState()
    val previewing = previewPct >= 0
    val storeRevision by model.store.revision.collectAsState()
    val demoAllowed = remember(storeRevision) { FocusIslandNotifier.isEnabled(model.store) && !model.store.flag("private") }
    LaunchedEffect(demoAllowed) { if (!demoAllowed) FocusIslandNotifier.cancelLivePreview(context) }
    val guide = rememberPermissionGuide()
    var pendingKey by remember { mutableStateOf("") }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }
    DisposableEffect(Unit) {
        onDispose { FocusIslandNotifier.cancelLivePreview(context) }
    }
    val runtimeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        refresh++
        val key = pendingKey
        pendingKey = ""
        if (key.isNotEmpty() && result.values.none { it }) restricted=restricted+key
        when {
            result.isNotEmpty() && result.values.all { it } -> model.alert("所选权限已授予")
            result.values.any { it } -> model.alert("仅使用你已允许的权限")
            key.isNotEmpty() -> model.alert("系统未授予权限。仍可使用其他功能，或查看应用设置。")
        }
    }
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            if (LocalFiles.remember(context.contentResolver, uri)) {
                model.store.put("download.exportDir", uri.toString())
                refresh++
                model.alert("已授权下载导出目录")
            } else model.alert("目录授权未生效，请重试")
        }
    }

    val profile = remember(refresh, context) { SystemIntegration.profile(context) }
    val permissions = remember(refresh, context,tv) {
        SystemIntegration.permissions(context).filterNot { tv && it.key==SystemIntegration.PERM_OVERLAY }
    }
    val focus = remember(refresh, context) { SystemIntegration.focusAllowed(context) }
    val promoted = remember(refresh, context) { SystemIntegration.promotedAllowed(context) }
    val xiaomi = remember(refresh, context) { SystemIntegration.isXiaomi(context) }

    SettingsPage(model,Screen.SystemAdapt) { groups,_ ->
        if ("permissions" in groups) section("permissions") {
            Section("权限与媒体存储")
            Panel {
                val grantedCount = permissions.count { it.granted }
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("已允许 $grantedCount 项 · 共 ${permissions.size} 项检查", style = typography.titleSmall,
                        fontWeight = FontWeight.SemiBold, color = palette.onSurface)
                    Text("包含可选权限与不适用的系统能力，不以全部开启为目标。媒体、通知与目录仍按需申请。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    if (tv) Text("部分电视没有权限管理或文件选择器。应用内小窗、私有缓存与在线点播可直接使用，仓库也可用手机扫码推送。",
                        style=typography.bodySmall,color=palette.onSurfaceVariant)
                    Buttons {
                        if (!tv) Action("一键申请媒体与通知权限", Icons.Outlined.PermMedia, primary = true) {
                            guide.explain(PermissionUse.MediaAlerts) {
                                val list = ArrayList<String>()
                                list.addAll(SystemIntegration.allMediaPermissions())
                                if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
                                pendingKey = SystemIntegration.PERM_MEDIA_VISUAL
                                runCatching { runtimeLauncher.launch(list.distinct().toTypedArray()) }
                                    .onFailure { pendingKey=""; model.alert("系统限制了批量申请，可按需逐项设置") }
                            }
                        }
                        Action("选择下载导出目录", Icons.Outlined.CreateNewFolder) {
                            guide.explain(PermissionUse.DownloadFolder) {
                                runCatching { folderLauncher.launch(null) }
                                    .onFailure { model.alert("设备没有提供目录选择器") }
                            }
                        }
                    }
                }
                permissions.forEach { item ->
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = palette.outlineVariant.copy(.48f))
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.label, style = typography.titleSmall, fontWeight = FontWeight.Medium, color = palette.onSurface)
                        val unsupported=remember(item.key,context,refresh) { SystemIntegration.unsupported(context,item.key) }
                        val permissionLabel = when {
                            unsupported!=null -> "未检测到硬件"
                            item.key == SystemIntegration.PERM_FOCUS && !xiaomi -> "不适用"
                            item.key == SystemIntegration.PERM_PROMOTED && profile.sdk < 36 -> "不适用"
                            item.key == SystemIntegration.PERM_FOCUS && focus == null -> "未确认"
                            item.key == SystemIntegration.PERM_PROMOTED && promoted == null -> "未确认"
                            item.granted -> "已允许"
                            else -> "未允许"
                        }
                        Text(permissionLabel, style = typography.labelMedium,
                            color = if (item.granted) palette.secondary else palette.onSurfaceVariant)
                        Text(unsupported ?: item.detail, style = typography.bodySmall, color = palette.onSurfaceVariant)
                        val runtimePerms = if (item.key in restricted) emptyArray() else SystemIntegration.runtimePermissionsFor(item.key)
                        if (unsupported==null && permissionLabel!="不适用") Action(
                            if (item.granted || item.key in restricted || permissionLabel=="未确认") "查看设置"
                            else if (runtimePerms.isNotEmpty()) "立即授权" else "去开启",
                            if (!item.granted && runtimePerms.isNotEmpty()) Icons.Outlined.CheckCircle else Icons.AutoMirrored.Outlined.OpenInNew
                        ) {
                            val folder = !item.granted && item.key == SystemIntegration.PERM_FILES
                            val request = !item.granted && runtimePerms.isNotEmpty()
                            guide.explain(PermissionUse.forKey(item.key),settings = !folder && !request) {
                                when {
                                    folder -> runCatching { folderLauncher.launch(null) }
                                        .onFailure { model.alert("设备没有提供目录选择器") }
                                    request -> {
                                        pendingKey = item.key
                                        runCatching { runtimeLauncher.launch(runtimePerms) }
                                            .onFailure {
                                                pendingKey=""
                                                restricted=restricted+item.key
                                                model.alert("系统未开放权限申请，可查看应用设置或继续使用其他功能")
                                            }
                                    }
                                    !SystemIntegration.openPermission(context,item.key) ->
                                        model.alert("当前系统没有可用的设置页面，请手动打开系统设置")
                                }
                            }
                        }
                    }
                }
            }
        }
        if ("island" in groups) section("island") {
            Section("超级岛与实时状态")
            Panel {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SavedToggle(model, FocusIslandNotifier.PREF_KEY, "启用实时状态适配",
                        "显示下载、联动与授权状态；播放使用系统原生媒体通知。", true)
                    Text("无需悬浮窗权限，显示方式由系统决定。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    HorizontalDivider(color = palette.outlineVariant)
                    Text("静态样式示例", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("以下为静态示例，不代表本机已支持系统岛。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    var scene by remember { mutableIntStateOf(0) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("下载", "联动", "扫码", "授权", "过期").forEachIndexed { index, label ->
                            Tag(label,scene == index) { scene = index }
                        }
                    }
                    val sample = when (scene) {
                        0 -> FocusIslandNotifier.downloadPayload("示例影片", 42, 100)
                        1 -> FocusIslandNotifier.linkPayload(true, "已连接 示例电脑 · 局域网")
                        2 -> FocusIslandNotifier.authPendingPayload("示例客户端")
                        3 -> FocusIslandNotifier.authCompletePayload("示例客户端")
                        else -> FocusIslandNotifier.authFailurePayload("示例客户端",expired=true)
                    }
                    IslandStyleSample(sample)
                    Text(when (scene) {
                        0 -> "真实进度与暂停、继续来自下载任务。"
                        1 -> "显示真实连接状态，不编造百分比。"
                        2 -> "扫码后会更新为等待确认或核验中。二维码、账号和凭据不会出现在通知中。"
                        3 -> "授权完成后可点按返回影院。"
                        else -> "若二维码过期，返回后请先刷新二维码。"
                    }, style = typography.bodySmall, color = palette.onSurfaceVariant)
                    Text("视频、音频和投屏使用系统原生媒体通知与超级岛，不接入自定义播放岛。",
                        style = typography.bodySmall,color = palette.onSurfaceVariant)
                    HorizontalDivider(color = palette.outlineVariant)
                    Text("发送通知演示", style = typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("仅发送模拟进度，请在通知栏核对实际显示。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    if (previewing) {
                        IslandStyleSample(FocusIslandNotifier.previewPayload(previewPct))
                    }
                    AdaptNotificationAction(if (previewing) "停止通知演示" else "发送通知演示", primary = true) {
                        if (previewing) {
                            FocusIslandNotifier.cancelLivePreview(context)
                            model.alert("通知演示已停止")
                        } else if (!demoAllowed) {
                            model.alert("请先启用实时状态适配；无痕模式不发送演示")
                        } else if (permissions.firstOrNull { it.key == SystemIntegration.PERM_NOTIFICATION }?.granted != true) {
                            model.alert("请先在系统设置中允许通知")
                        } else {
                            FocusIslandNotifier.startLivePreview(context, scope,
                                onDone = { model.alert("通知演示已结束，请手动核对系统显示") },
                                onFailure = { model.alert(it) })
                        }
                    }
                    AdaptNotificationAction("查看通知通道") {
                        guide.explain(PermissionUse.Focus, settings = true) {
                            NotificationChannels.ensure(context)
                            if (!SystemIntegration.openNotificationSettings(context, NotificationChannels.LIVE_ISLAND))
                                SystemIntegration.openNotificationSettings(context)
                        }
                    }
                    AdaptNotificationAction("扫码与授权进度") {
                        guide.explain(PermissionUse.Focus, settings = true) {
                            NotificationChannels.ensure(context)
                            if (!SystemIntegration.openNotificationSettings(context, NotificationChannels.AUTH_PENDING))
                                SystemIntegration.openNotificationSettings(context)
                        }
                    }
                    AdaptNotificationAction("授权完成悬浮提醒") {
                        guide.explain(PermissionUse.HeadsUp, settings = true) {
                            NotificationChannels.ensure(context)
                            if (!SystemIntegration.openNotificationSettings(context, NotificationChannels.AUTH))
                                SystemIntegration.openNotificationSettings(context)
                        }
                    }
                    Text("如未弹出授权提醒，请在通知设置中允许悬浮通知。超级岛的位置和样式由系统决定。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                }
            }
        }
        if ("widgets" in groups) section("widgets") {
            Section("桌面小部件")
            Panel {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (profile.hyperOs)
                            "支持澎湃OS 与原生安卓桌面（深色/浅色自适应，默认 4×2 可缩放）。若使用系统添加入口，请长按桌面空白处 → 添加小部件 → 划至底部「安卓小部件」或直接搜索「流光影院」，也可点击下方一键添加。"
                        else
                            "支持原生安卓桌面，深色/浅色自适应，默认 4×2 可缩放。可点击下方一键固定或长按桌面空白处手动添加。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant
                    )
                    Entry("流光影院 · 继续观看", "展示最近观看片名、分集、进度与播放状态，一键继续",
                        Icons.Outlined.History) {
                        if (!SystemIntegration.pinContinueWidget(context))
                            model.alert("当前桌面不支持一键固定，请在桌面小部件中心底部「安卓小部件」中搜索「流光影院」添加")
                    }
                    HorizontalDivider(Modifier.padding(start = 62.dp, end = 12.dp), color = palette.outlineVariant.copy(.48f))
                    Entry("流光影院 · 快捷与联动", "电脑联动实时状态条，直达搜索、点播、直播与我的频道",
                        Icons.Outlined.Widgets) {
                        if (!SystemIntegration.pinHubWidget(context))
                            model.alert("当前桌面不支持一键固定，请在桌面小部件中心底部「安卓小部件」中搜索「流光影院」添加")
                    }
                    Action("一键添加两个桌面小部件", Icons.AutoMirrored.Outlined.AddToHomeScreen, primary = true, modifier = Modifier.fillMaxWidth()) {
                        val result = SystemIntegration.pinWidgets(context, both = true)
                        if (result.none { it.second }) {
                            model.alert("桌面暂不支持一键固定，请在桌面小部件 → 安卓小部件中搜索「流光影院」添加")
                        } else {
                            val count = result.count { it.second }
                            model.alert("已请求添加到桌面：$count 个小部件")
                        }
                    }
                }
            }
        }
        if ("device" in groups) section("device") {
            Section("设备与系统")
            Panel {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.PhoneAndroid, null, Modifier.size(20.dp), tint = palette.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(profile.osLabel, Modifier.weight(1f), style = typography.titleMedium, fontWeight = FontWeight.SemiBold, color = palette.onSurface)
                    }
                    Text("${if (profile.model.startsWith(profile.brand,true)) profile.model else "${profile.brand} ${profile.model}"} · API ${profile.sdk}",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    Text("能力检测，实际显示以系统为准。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    HorizontalDivider(color = palette.outlineVariant)
                    Text("超级岛 / 焦点通知", style = typography.titleSmall, color = palette.onSurface)
                    Text(SystemIntegration.focusCapabilityDetail(xiaomi, focus),
                        style = typography.bodySmall, color = if (focus == true) palette.secondary else palette.onSurfaceVariant)
                    Text("Android 实时通知", style = typography.titleSmall, color = palette.onSurface)
                    Text(SystemIntegration.promotedCapabilityDetail(profile.sdk, promoted),
                        style = typography.bodySmall, color = if (promoted == true) palette.secondary else palette.onSurfaceVariant)
                    Text("播放与投屏保留系统媒体控制。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                }
            }
            Section("系统设置直达")
            Panel {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("部分设备只提供应用列表或系统设置首页。打开页面后，请选择流光影院。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    if (xiaomi) Action("自启动管理", Icons.Outlined.Autorenew) {
                        guide.explain(PermissionUse.Autostart, settings = true) {
                            if (!SystemIntegration.openAutoStart(context)) model.alert("无法打开自启动设置")
                        }
                    }
                    Action("应用权限编辑", Icons.Outlined.Security) {
                        guide.explain(PermissionUse.App, settings = true) {
                            if (!SystemIntegration.openPermissionsEditor(context)) model.alert("无法打开权限编辑")
                        }
                    }
                    if (profile.hyperOs || profile.miui) {
                        Action("后台弹出界面（授权后自动返回）", Icons.Outlined.FlipToFront) {
                            guide.explain(PermissionUse.Return, settings = true) {
                                if (!SystemIntegration.openBackgroundStartSettings(context)) model.alert("无法打开权限编辑")
                            }
                        }
                    }
                    Action("省电策略 / 电池优化白名单", Icons.Outlined.BatteryAlert) {
                        guide.explain(PermissionUse.Battery, settings = true) {
                            if (!SystemIntegration.openBatterySettings(context)) model.alert("无法打开电池优化设置")
                        }
                    }
                    Action("通知与超级岛设置", Icons.Outlined.Notifications) {
                        guide.explain(PermissionUse.Focus, settings = true) {
                            if (!SystemIntegration.openNotificationSettings(context)) model.alert("无法打开通知设置")
                        }
                    }
                    if (!tv) Action("悬浮窗权限", Icons.Outlined.PictureInPictureAlt) {
                        guide.explain(PermissionUse.Overlay, settings = true) {
                            if (!SystemIntegration.openOverlaySettings(context)) model.alert("无法打开悬浮窗设置")
                        }
                    }
                    Action("安装未知应用", Icons.Outlined.SystemUpdate) {
                        guide.explain(PermissionUse.Install, settings = true) {
                            if (!SystemIntegration.openInstallSettings(context)) model.alert("无法打开安装来源设置")
                        }
                    }
                    Action("应用详情", Icons.Outlined.Apps) {
                        guide.explain(PermissionUse.App, settings = true) {
                            if (!SystemIntegration.openPermission(context, "")) model.alert("无法打开应用详情")
                        }
                    }
                }
            }
        }
    }
}

/** App-only style sample. It deliberately does not imitate an OEM cutout or floating player. */
@Composable
private fun IslandStyleSample(payload: FocusPayload) {
    val accent = when (FocusIslandNotifier.tone(payload)) {
        FocusIslandNotifier.Tone.ACTION -> palette.tertiary
        FocusIslandNotifier.Tone.CONNECTION -> palette.secondary
        FocusIslandNotifier.Tone.COMPLETE -> LocalPositive.current
        FocusIslandNotifier.Tone.NEUTRAL -> palette.onSurfaceVariant
    }
    Column(Modifier.fillMaxWidth().clip(radius).background(palette.surfaceVariant)
        .padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(painterResource(FocusIslandNotifier.icon(payload)), null, Modifier.size(40.dp)
                .clip(androidx.compose.foundation.shape.CircleShape).background(accent.copy(alpha=.14f))
                .padding(8.dp), tint = accent)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(payload.title, style = typography.titleMedium, fontWeight = FontWeight.SemiBold, color = palette.onSurface)
                Text(payload.content, style = typography.bodySmall, color = palette.onSurfaceVariant)
            }
        }
        Text(FocusIslandNotifier.pillText(payload), Modifier.clip(controlRadius)
            .background(accent.copy(alpha = .12f)).padding(horizontal = 10.dp, vertical = 6.dp),
            style = typography.labelMedium, fontWeight = FontWeight.SemiBold, color = accent)
        val pct = FocusIslandNotifier.percent(payload)
        if (pct >= 0) LinearProgressIndicator(
            progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().height(4.dp).clip(glassPill),
            color = accent, trackColor = palette.outlineVariant.copy(alpha = .5f))
    }
}

/** Full-width, wrapping entry points: red for the action, blue for system selection/navigation. */
@Composable
private fun AdaptNotificationAction(title: String, primary: Boolean = false, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp).focusRing(controlRadius),
        shape = controlRadius, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) palette.tertiary else palette.primaryContainer,
            contentColor = if (primary) {
                if (LocalDaylight.current.light) Color.White else Color(0xff101218)
            } else palette.secondary
        )) {
        Text(title, style = typography.labelLarge)
    }
}
