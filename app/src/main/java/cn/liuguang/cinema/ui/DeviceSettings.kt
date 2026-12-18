package cn.liuguang.cinema.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AddToHomeScreen
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.LocalFiles
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.SystemIntegration

/** System permission center and HyperOS / Android adaptation dashboard. */
@Composable
fun SystemAdapt(model: CinemaModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var previewing by remember { mutableStateOf(false) }
    var pendingKey by remember { mutableStateOf("") }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }
    DisposableEffect(Unit) {
        onDispose { if (previewing) FocusIslandNotifier.cancelLivePreview(context) }
    }
    val runtimeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        refresh++
        val key = pendingKey
        pendingKey = ""
        if (result.values.any { it }) {
            model.alert("权限已授予")
        } else if (key.isNotEmpty()) {
            // Permanently denied or declined: guide cleanly to system settings.
            if (!SystemIntegration.openPermission(context, key))
                model.alert("请在系统设置中手动开启对应权限")
        }
    }
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            if (LocalFiles.remember(context.contentResolver, uri)) {
                model.store.put("download.exportDir", uri.toString())
                refresh++
                model.alert("已授权本地下载与缓存目录")
            } else model.alert("目录授权未生效，请重试")
        }
    }

    val profile = remember(refresh, context) { SystemIntegration.profile(context) }
    val permissions = remember(refresh, context) { SystemIntegration.permissions(context) }
    val focus = remember(refresh, context) { SystemIntegration.focusAllowed(context) }
    val promoted = remember(refresh, context) { SystemIntegration.promotedAllowed(context) }

    FormPage(model, Screen.SystemAdapt.title) {
        Section("设备与系统")
        Panel {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.PhoneAndroid, null, Modifier.size(20.dp), tint = palette.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(profile.osLabel, style = typography.titleMedium, fontWeight = FontWeight.SemiBold, color = palette.onSurface)
                }
                Text("${profile.brand} ${profile.model} · Android ${profile.android}（API ${profile.sdk}）",
                    style = typography.bodySmall, color = palette.onSurfaceVariant)
                Text(when {
                    profile.hyperOs -> "已识别小米澎湃OS：支持超级岛实况胶囊、Android 16+ 实时通知与桌面小部件"
                    profile.miui -> "已识别 MIUI：可通过权限编辑与省电策略保持后台联动与下载稳定"
                    else -> "原生 Android 设备：使用标准 Promoted Ongoing 实时通知与原生桌面小部件"
                }, style = typography.bodySmall, color = palette.onSurfaceVariant)
                if (profile.hyperOs) {
                    Text("超级岛 / 焦点通知：" + when {
                        promoted == true -> "已就绪（Android 16+ 实况胶囊与澎湃OS 超级岛已连通）"
                        focus == true -> "已允许"
                        focus == false -> "尚未开启，请在通知设置中允许"
                        else -> "可在下方通知设置中检查超级岛开关"
                    }, style = typography.bodySmall, color = if (promoted == true || focus == true) palette.primary else palette.onSurfaceVariant)
                } else {
                    Text("Android 16+ 实时通知：" + when (promoted) {
                        true -> "已允许发布持续实况胶囊通知"
                        false -> "未允许，可在通知设置中开启"
                        null -> "当前系统版本低于 Android 16，使用标准通知样式"
                    }, style = typography.bodySmall, color = if (promoted == true) palette.primary else palette.onSurfaceVariant)
                }
            }
        }

        Section("超级岛与实时状态")
        Panel {
            val previewPct by FocusIslandNotifier.previewProgress.collectAsState()
            val animPct by animateFloatAsState(
                targetValue = if (previewPct >= 0) previewPct / 100f else 0.42f,
                animationSpec = tween(if (LocalLayout.current.reduce) 0 else 420),
                label = "超级岛预览进度"
            )
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Visual live Super Island capsule preview banner
                Box(
                    Modifier.fillMaxWidth().clip(largeRadius)
                        .background(Brush.horizontalGradient(listOf(Color(0xff0b1622), Color(0xff13283d), Color(0xff0b1622))))
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier.size(28.dp).clip(CircleShape).background(Color(0xff72e4ff).copy(alpha = 0.18f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp), tint = Color(0xff72e4ff))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (previewPct >= 0) "超级岛实时演示中" else "流光影院 · 超级岛实况胶囊",
                                    style = typography.labelLarge, color = Color.White, fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    if (previewPct >= 0) "顶部状态栏胶囊同步进度 $previewPct%" else "覆盖播放 · 下载 · 电脑联动 · 投屏 · 授权返回五大场景",
                                    style = typography.labelSmall, color = Color.White.copy(alpha = 0.72f)
                                )
                            }
                            Box(
                                Modifier.clip(glassPill).background(Color(0xff72e4ff).copy(alpha = 0.22f))
                                    .padding(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (previewPct >= 0) "播放 $previewPct%" else "实况就绪",
                                    style = typography.labelSmall, color = Color(0xff72e4ff), fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        LinearProgressIndicator(
                            progress = { animPct },
                            modifier = Modifier.fillMaxWidth().height(3.dp).clip(glassPill),
                            color = Color(0xff72e4ff),
                            trackColor = Color.White.copy(alpha = 0.16f)
                        )
                    }
                }
                SavedToggle(
                    model,
                    FocusIslandNotifier.PREF_KEY,
                    "启用超级岛 / 实时进度胶囊",
                    "离线下载、电脑深度联动及客户端授权完成时展示状态栏实况胶囊；视频与音频播放默认交由澎湃OS / 系统原生媒体超级岛接管",
                    true
                )
                Text(
                    "使用独立静默高优先级通道「超级岛与实时状态」，不响铃、不震动，并同时兼容 Android 16+ Promoted Ongoing 与澎湃OS 焦点协议。",
                    style = typography.bodySmall,
                    color = palette.onSurfaceVariant
                )
                Buttons {
                    Action(
                        if (previewing) "停止超级岛演示" else "实时演示超级岛",
                        if (previewing) Icons.Outlined.StopCircle else Icons.Outlined.Bolt,
                        primary = true
                    ) {
                        if (previewing) {
                            FocusIslandNotifier.cancelLivePreview(context)
                            previewing = false
                            model.alert("已关闭超级岛演示")
                        } else {
                            previewing = true
                            FocusIslandNotifier.startLivePreview(context, scope) { previewing = false }
                            model.alert("已发送超级岛实时进度演示（请查看顶部状态栏胶囊）")
                        }
                    }
                    Action("通道设置", Icons.Outlined.NotificationsActive) {
                        NotificationChannels.ensure(context)
                        if (!SystemIntegration.openNotificationSettings(context, NotificationChannels.LIVE_ISLAND))
                            SystemIntegration.openNotificationSettings(context)
                    }
                }
            }
        }

        Section("权限与媒体存储")
        Panel {
            val grantedCount = permissions.count { it.granted }
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("已就绪 $grantedCount / ${permissions.size} 项系统能力", style = typography.titleSmall,
                        fontWeight = FontWeight.SemiBold, color = palette.onSurface)
                    Text("${(grantedCount * 100 / permissions.size.coerceAtLeast(1))}%", style = typography.labelMedium,
                        color = LocalPositive.current, fontWeight = FontWeight.Bold)
                }
                LinearProgressIndicator(
                    progress = { grantedCount.toFloat() / permissions.size.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(glassPill),
                    color = LocalPositive.current,
                    trackColor = palette.outlineVariant.copy(alpha = 0.35f)
                )
                Text("为下载、缓存、本地播放与扫码提供完整媒体与通知权限，所有权限按需申请。",
                    style = typography.bodySmall, color = palette.onSurfaceVariant)
                Buttons {
                    Action("一键申请媒体与通知权限", Icons.Outlined.PermMedia, primary = true) {
                        val list = ArrayList<String>()
                        list.addAll(SystemIntegration.allMediaPermissions())
                        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
                        pendingKey = SystemIntegration.PERM_MEDIA_VISUAL
                        runCatching { runtimeLauncher.launch(list.distinct().toTypedArray()) }
                            .onFailure { SystemIntegration.openPermissionsEditor(context) }
                    }
                    Action("授权缓存文件夹", Icons.Outlined.CreateNewFolder) {
                        runCatching { folderLauncher.launch(null) }
                            .onFailure { model.alert("设备没有提供目录选择器") }
                    }
                }
            }
            permissions.forEachIndexed { idx, item ->
                HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = palette.outlineVariant.copy(.48f))
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(item.label, Modifier.weight(1f), style = typography.titleSmall,
                            fontWeight = FontWeight.Medium, color = palette.onSurface)
                        Text(if (item.granted) "已允许" else "未允许", style = typography.labelMedium,
                            color = if (item.granted) LocalPositive.current else palette.error)
                    }
                    Text(item.detail, style = typography.bodySmall, color = palette.onSurfaceVariant)
                    val runtimePerms = SystemIntegration.runtimePermissionsFor(item.key)
                    Action(
                        if (item.granted) "查看设置" else if (runtimePerms.isNotEmpty()) "立即授权" else "去开启",
                        if (!item.granted && runtimePerms.isNotEmpty()) Icons.Outlined.CheckCircle else Icons.AutoMirrored.Outlined.OpenInNew
                    ) {
                        if (!item.granted && item.key == SystemIntegration.PERM_FILES) {
                            runCatching { folderLauncher.launch(null) }
                                .onFailure { SystemIntegration.openPermission(context, item.key) }
                        } else if (!item.granted && runtimePerms.isNotEmpty()) {
                            pendingKey = item.key
                            runCatching { runtimeLauncher.launch(runtimePerms) }
                                .onFailure { SystemIntegration.openPermission(context, item.key) }
                        } else if (!SystemIntegration.openPermission(context, item.key)) {
                            model.alert("当前系统没有可用的设置页面，请手动打开系统设置")
                        }
                    }
                }
            }
        }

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
                    if (Build.VERSION.SDK_INT < 26) {
                        model.alert("当前系统版本不支持一键固定，请在桌面手动添加")
                    } else if (result.isEmpty() || result.none { it.second }) {
                        model.alert("桌面暂不支持一键固定，请在桌面小部件 → 安卓小部件中搜索「流光影院」添加")
                    } else {
                        val count = result.count { it.second }
                        model.alert("已请求添加到桌面：$count 个小部件")
                    }
                }
            }
        }

        Section("系统设置直达")
        Panel {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("适配小米澎湃OS 与原生 Android 设置项，所有私有入口均带标准设置兜底。",
                    style = typography.bodySmall, color = palette.onSurfaceVariant)
                Action("自启动管理", Icons.Outlined.Autorenew) {
                    if (!SystemIntegration.openAutoStart(context)) model.alert("无法打开自启动设置")
                }
                Action("应用权限编辑", Icons.Outlined.Security) {
                    if (!SystemIntegration.openPermissionsEditor(context)) model.alert("无法打开权限编辑")
                }
                if (profile.hyperOs || profile.miui) {
                    Action("后台弹出界面（授权后自动返回）", Icons.Outlined.FlipToFront) {
                        if (!SystemIntegration.openBackgroundStartSettings(context)) model.alert("无法打开权限编辑")
                    }
                }
                Action("省电策略 / 电池优化白名单", Icons.Outlined.BatteryAlert) {
                    if (!SystemIntegration.openBatterySettings(context)) model.alert("无法打开电池优化设置")
                }
                Action("通知与超级岛设置", Icons.Outlined.Notifications) {
                    if (!SystemIntegration.openNotificationSettings(context)) model.alert("无法打开通知设置")
                }
                Action("悬浮窗权限", Icons.Outlined.PictureInPictureAlt) {
                    if (!SystemIntegration.openOverlaySettings(context)) model.alert("无法打开悬浮窗设置")
                }
                Action("安装未知应用", Icons.Outlined.SystemUpdate) {
                    if (!SystemIntegration.openInstallSettings(context)) model.alert("无法打开安装来源设置")
                }
                Action("应用详情（兜底入口）", Icons.Outlined.Apps) {
                    if (!SystemIntegration.openPermission(context, "")) model.alert("无法打开应用详情")
                }
            }
        }
    }
}
