package cn.liuguang.cinema.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cn.liuguang.cinema.platform.SystemIntegration

internal enum class PermissionUse(val title: String, val purpose: String, val alternative: String) {
    Login("授权完成提醒","切到官方客户端后，用通知告知你授权进度、成功、失败或过期。点按结果通知就能返回，通知不含账号或二维码。",
        "不开启也能扫码登录，确认后请手动切回流光影院。"),
    HeadsUp("悬浮通知","在「授权完成提醒」通知类别中开启悬浮通知，授权成功、失败或过期时可以看到返回入口。应用总开关和通知类别需要分别允许。",
        "关闭悬浮提醒后，可以从通知栏或最近任务返回。"),
    Return("后台弹出界面","在「其他权限」中允许「后台弹出界面」，系统可能允许流光影院在授权成功后自动回到前台。此权限适用于整个应用。",
        "你可以保留关闭状态，点按完成通知或从最近任务返回。"),
    Scanner("使用客户端扫一扫","此版本的客户端不接收直接授权链接。继续会将二维码存到相册，并打开官方客户端。请在客户端点「扫一扫」，再从相册选择刚保存的图片。",
        "请勿转发，图片可能同步到云相册。Android 10 及以上会在本次授权结束时尝试清除临时图片。也可用另一台设备扫码。"),
    QrAlbum("保存授权二维码","旧版 Android 需要存储权限才能把这张二维码写入相册。二维码可用于授权，请勿转发，用完后请删除。",
        "也可以直接打开官方客户端，或用另一台设备扫码。"),
    Camera("扫码使用相机","相机只用于读取当前取景框内的二维码，关闭扫码页就停止使用。","可改用手动输入、粘贴地址或配对串。"),
    Nearby("连接蓝牙设备","读取已配对的设备并连接你选择的电脑，用于传输配对和站点联动数据。","可改用局域网或数据线。"),
    Lan("访问局域网","用于发现或连接同一网络中的投屏设备、媒体服务器和电脑。","可以继续播放本地文件和在线内容。"),
    Visual("照片与视频","读取系统允许访问的图片和视频，用于浏览本地媒体。","可以用系统选择器单独打开视频。"),
    Audio("音乐与音频","读取系统允许访问的音频，用于浏览和播放本地音乐。","可以单独选择音频文件。"),
    Media("访问本机媒体","按系统允许的范围读取本机照片、视频和音频，用于媒体库和离线管理。","也可以只选择单个文件或文件夹。"),
    MediaAlerts("媒体与通知","读取你允许的照片、视频、音频并显示离线下载、联动和授权进度。系统可能分次询问。","每项均可单独选择，拒绝后仍能手动打开文件。"),
    LibraryFolder("添加媒体文件夹","系统选择器将授予并保留所选目录的读取权限，用于建立和刷新媒体库。","也可以只打开单个文件。"),
    DownloadFolder("选择下载目录","仅为你选定的文件夹保留访问权限，将离线文件导出到该目录。","可继续使用应用内的默认存储位置。"),
    Notification("发送通知","用于显示下载和联动进度、授权结果和更新提示。","仍可在应用内查看进度和结果。"),
    Link("联动状态通知","连接电脑时，通过通知显示联动状态和停止入口。","也可以在联动页面查看状态并手动停止。"),
    Focus("实时状态与超级岛","让系统显示下载进度、联动状态和授权结果。具体样式取决于设备和通知设置。","关闭实时状态仍可在应用内查看进度。"),
    Autostart("自启动设置","允许系统在满足条件时启动应用，便于保持电脑联动。可能增加电量消耗。","不开启也能手动打开应用并连接。"),
    Battery("后台运行设置","调整电池限制有助于在锁屏后继续播放、下载或联动，可能增加耗电。","保持默认限制也能在前台使用这些功能。"),
    Overlay("显示在其他应用上层","允许应用在其他界面上方显示窗口。该权限影响整个应用，可在系统设置中撤销。","授权提醒只需要通知权限，可不开启悬浮窗。"),
    Install("允许安装更新","允许流光影院向系统提交已校验的更新安装包。安装仍须你在系统中确认。","可前往发布页，自行下载并安装更新。"),
    App("管理应用权限","打开系统中的流光影院设置。可以逐项查看和修改权限。","无需一次开启全部权限。"),
    Developer("数据线联动","将打开开发者选项。USB 调试允许已授权的电脑控制手机，请仅连接可信电脑，使用后可关闭。","也可改用局域网或蓝牙联动。");

    companion object {
        fun forKey(key: String) = when (key) {
            SystemIntegration.PERM_NOTIFICATION -> Notification
            SystemIntegration.PERM_FOCUS, SystemIntegration.PERM_PROMOTED -> Focus
            SystemIntegration.PERM_BATTERY -> Battery
            SystemIntegration.PERM_CAMERA -> Camera
            SystemIntegration.PERM_BLUETOOTH -> Nearby
            SystemIntegration.PERM_LOCAL_NETWORK -> Lan
            SystemIntegration.PERM_MEDIA_VISUAL -> Visual
            SystemIntegration.PERM_MEDIA_AUDIO -> Audio
            SystemIntegration.PERM_FILES -> DownloadFolder
            SystemIntegration.PERM_OVERLAY -> Overlay
            SystemIntegration.PERM_INSTALL -> Install
            else -> App
        }
    }
}

/** A page-scoped, single-use action. Never serialize pending callbacks across process death. */
internal class PermissionGuide {
    class Prompt(val use: PermissionUse, val settings: Boolean, val agree: () -> Unit,
                 val skip: (() -> Unit)?, val cancel: () -> Unit)
    var current by mutableStateOf<Prompt?>(null)
        private set

    fun explain(use: PermissionUse, settings: Boolean = false, skip: (() -> Unit)? = null,
                cancel: () -> Unit = {}, agree: () -> Unit) {
        if (current == null) current = Prompt(use,settings,agree,skip,cancel)
    }
    fun accept(prompt: Prompt) = consume(prompt,prompt.agree)
    fun dismiss(prompt: Prompt) = consume(prompt,prompt.cancel)
    fun skip(prompt: Prompt) = consume(prompt,prompt.skip ?: prompt.cancel)
    private fun consume(prompt: Prompt, action: () -> Unit) {
        if (current !== prompt) return
        current = null
        action()
    }
}

@Composable internal fun rememberPermissionGuide(key: Any? = Unit): PermissionGuide {
    val guide = remember(key) { PermissionGuide() }
    val prompt = guide.current
    if (prompt != null) {
        Dialog(onDismissRequest = { guide.dismiss(prompt) }) {
            Column(Modifier.widthIn(max=420.dp).fillMaxWidth().clip(largeRadius)
                .background(palette.surface.copy(alpha=1f)).verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(prompt.use.title,style=typography.titleLarge,color=palette.onSurface)
                Text(prompt.use.purpose,style=typography.bodyMedium,color=palette.onSurface)
                Text(prompt.use.alternative,style=typography.bodyMedium,color=palette.onSurface.copy(alpha=.86f))
                Action(if (prompt.settings) "同意，前往设置" else "同意并继续",Icons.Outlined.VerifiedUser,
                    primary=true,modifier=Modifier.fillMaxWidth()) { guide.accept(prompt) }
                if (prompt.skip != null) TextButton({ guide.skip(prompt) },Modifier.fillMaxWidth()) {
                    Text("不开启提醒，继续登录")
                }
                TextButton({ guide.dismiss(prompt) },Modifier.fillMaxWidth()) { Text("暂不") }
            }
        }
    }
    return guide
}

/** The scanner's library asks for CAMERA when opened. Explain before entering that activity. */
@Composable internal fun rememberCameraAccess(): (action: () -> Unit) -> Unit {
    val context = LocalContext.current
    val guide = rememberPermissionGuide()
    return { action ->
        if (runCatching { context.checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) action()
        else guide.explain(PermissionUse.Camera,agree=action)
    }
}
