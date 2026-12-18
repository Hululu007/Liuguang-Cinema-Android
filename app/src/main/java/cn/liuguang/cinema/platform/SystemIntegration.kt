package cn.liuguang.cinema.platform

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.LocalNetwork
import cn.liuguang.cinema.widget.CinemaHubWidgetProvider
import cn.liuguang.cinema.widget.ContinueWatchingWidgetProvider

/** HyperOS / MIUI / native Android capability detection and safe system-settings entry points. */
object SystemIntegration {
    const val PERM_NOTIFICATION = "notification"
    const val PERM_FOCUS = "focus"
    const val PERM_PROMOTED = "promoted"
    const val PERM_BATTERY = "battery"
    const val PERM_CAMERA = "camera"
    const val PERM_BLUETOOTH = "bluetooth"
    const val PERM_LOCAL_NETWORK = "local_network"
    const val PERM_MEDIA_VISUAL = "media_visual"
    const val PERM_MEDIA_AUDIO = "media_audio"
    const val PERM_FILES = "files"
    const val PERM_OVERLAY = "overlay"
    const val PERM_INSTALL = "install"

    private const val MIUI_FOCUS_AUTHORITY = "content://miui.statusbar.notification.public"
    private const val MIUI_SECURITY = "com.miui.securitycenter"
    private const val MIUI_POWER = "com.miui.powerkeeper"

    data class DeviceProfile(
        val brand: String,
        val manufacturer: String,
        val model: String,
        val android: String,
        val sdk: Int,
        val hyperOs: Boolean,
        val miui: Boolean,
        val osLabel: String
    )

    data class PermissionStatus(
        val key: String,
        val label: String,
        val granted: Boolean,
        val detail: String
    )

    private val systemProperties by lazy {
        runCatching {
            val type = Class.forName("android.os.SystemProperties")
            type.getMethod("get", String::class.java)
        }.getOrNull()
    }

    fun property(key: String): String = runCatching {
        systemProperties?.invoke(null, key) as? String ?: ""
    }.getOrDefault("").trim()

    internal fun profileFrom(
        hyperName: String,
        hyperCode: String,
        miuiVersion: String,
        manufacturer: String,
        brand: String,
        model: String,
        android: String,
        sdk: Int
    ): DeviceProfile {
        val hyperOs = hyperName.isNotBlank() || hyperCode.isNotBlank()
        val miui = !hyperOs && miuiVersion.isNotBlank()
        val label = when {
            hyperOs -> {
                val version = hyperName.ifBlank { hyperCode }
                "小米澎湃OS ${version.ifBlank { "HyperOS" }}"
            }
            miui -> "MIUI $miuiVersion"
            else -> "原生 Android $android"
        }
        return DeviceProfile(brand.ifBlank { manufacturer }, manufacturer, model, android, sdk, hyperOs, miui, label)
    }

    fun profile(context: Context): DeviceProfile = profileFrom(
        property("ro.mi.os.version.name"),
        property("ro.mi.os.version.code"),
        property("ro.miui.ui.version.name"),
        Build.MANUFACTURER.orEmpty(),
        Build.BRAND.orEmpty(),
        Build.MODEL.orEmpty(),
        Build.VERSION.RELEASE.orEmpty(),
        Build.VERSION.SDK_INT
    )

    fun isXiaomi(context: Context): Boolean {
        val manufacturer = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()
        return manufacturer.contains("xiaomi") || brand.contains("xiaomi") ||
            manufacturer.contains("redmi") || brand.contains("redmi") ||
            manufacturer.contains("poco") || brand.contains("poco") ||
            property("ro.mi.os.version.name").isNotBlank() || property("ro.miui.ui.version.name").isNotBlank()
    }

    /**
     * Xiaomi's public focus-notification provider. Returns null when unavailable (non-Xiaomi or provider rejected).
     */
    fun focusAllowed(context: Context): Boolean? {
        if (!isXiaomi(context)) return null
        val uri = Uri.parse(MIUI_FOCUS_AUTHORITY)
        val extras = Bundle().apply {
            putString("param_pkg", context.packageName)
            putString("package", context.packageName)
            putString("pkg", context.packageName)
            putString("packageName", context.packageName)
            putString("permName", "miui.focus.permission")
        }
        val attempts = listOf(null to extras, context.packageName to extras, context.packageName to null)
        for ((arg, extra) in attempts) {
            val result = runCatching {
                context.contentResolver.call(uri, "canShowFocus", arg, extra)
            }.getOrNull() ?: continue
            if (result.containsKey("canShowFocus")) {
                return readFocusFlag(result, "canShowFocus")
            }
            if (result.containsKey("result")) {
                return readFocusFlag(result, "result")
            }
            if (result.containsKey("show")) {
                return readFocusFlag(result, "show")
            }
        }
        return null
    }

    private fun readFocusFlag(bundle: Bundle, key: String): Boolean? {
        val text = bundle.getString(key)
        if (text != null) return text.equals("true", true) || text == "1"
        val intVal = bundle.getInt(key, Int.MIN_VALUE)
        if (intVal != Int.MIN_VALUE) return intVal != 0
        return bundle.getBoolean(key, false)
    }

    fun promotedAllowed(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < 36) return null
        return runCatching {
            context.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() ?: false
        }.getOrNull()
    }

    fun batteryUnrestricted(context: Context): Boolean = runCatching {
        val power = context.getSystemService(PowerManager::class.java)
        power?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun mediaVisualPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT == 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_IMAGES
        )
        Build.VERSION.SDK_INT <= 29 -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun mediaAudioPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
        Build.VERSION.SDK_INT <= 29 -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun allMediaPermissions(): Array<String> =
        (mediaVisualPermissions().toList() + mediaAudioPermissions().toList()).distinct().toTypedArray()

    fun hasMediaVisual(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 34 ->
            granted(context, Manifest.permission.READ_MEDIA_VIDEO) ||
                granted(context, Manifest.permission.READ_MEDIA_IMAGES) ||
                granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT == 33 ->
            granted(context, Manifest.permission.READ_MEDIA_VIDEO) ||
                granted(context, Manifest.permission.READ_MEDIA_IMAGES)
        else -> granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun hasFullMediaVisual(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 33 ->
            granted(context, Manifest.permission.READ_MEDIA_VIDEO) &&
                granted(context, Manifest.permission.READ_MEDIA_IMAGES)
        else -> granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun hasMediaAudio(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 33 -> granted(context, Manifest.permission.READ_MEDIA_AUDIO)
        else -> granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun hasFileAccess(context: Context): Boolean {
        val persisted = runCatching { context.contentResolver.persistedUriPermissions.isNotEmpty() }.getOrDefault(false)
        return persisted || hasMediaVisual(context) || hasMediaAudio(context)
    }

    fun runtimePermissionsFor(key: String): Array<String> = when (key) {
        PERM_NOTIFICATION -> if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        PERM_CAMERA -> arrayOf(Manifest.permission.CAMERA)
        PERM_BLUETOOTH -> if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()
        PERM_MEDIA_VISUAL -> mediaVisualPermissions()
        PERM_MEDIA_AUDIO -> mediaAudioPermissions()
        PERM_FILES -> allMediaPermissions()
        else -> emptyArray()
    }

    fun permissions(context: Context): List<PermissionStatus> {
        val notifications = runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(false)
        val focus = focusAllowed(context)
        val promoted = promotedAllowed(context)
        val battery = batteryUnrestricted(context)
        val camera = granted(context, Manifest.permission.CAMERA)
        val bluetooth = if (Build.VERSION.SDK_INT >= 31)
            granted(context, Manifest.permission.BLUETOOTH_CONNECT) else
            granted(context, Manifest.permission.BLUETOOTH)
        val local = LocalNetwork.allowed(context)
        val visual = hasMediaVisual(context)
        val fullVisual = hasFullMediaVisual(context)
        val audio = hasMediaAudio(context)
        val files = hasFileAccess(context)
        val overlay = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        val install = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        return listOf(
            PermissionStatus(PERM_NOTIFICATION, "通知权限", notifications,
                if (notifications) "已允许发送播放、下载与更新通知" else "未允许，播放控制与下载进度无法显示"),
            PermissionStatus(PERM_FOCUS, "超级岛 / 焦点通知", focus == true || promoted == true, when {
                promoted == true && profile(context).hyperOs -> "澎湃OS 已允许 Android 16+ 超级岛实况通知"
                focus == true -> "澎湃OS 已允许展示焦点通知"
                focus == false -> "澎湃OS 尚未允许，请在通知权限中开启"
                else -> if (isXiaomi(context)) "可在通知设置与权限编辑中检查超级岛开关" else "当前非小米设备，使用标准实时通知"
            }),
            PermissionStatus(PERM_PROMOTED, "Android 16+ 实时通知", promoted == true, when {
                promoted == true -> "系统已允许发布 Promoted Ongoing 实时通知"
                promoted == false -> "Android 16+ 未允许实时通知，可在通知设置中开启"
                else -> "需要 Android 16（API 36）及以上"
            }),
            PermissionStatus(PERM_MEDIA_VISUAL, "照片和视频权限", visual, when {
                fullVisual -> "已允许访问照片和视频，用于离线缓存、相册二维码与本地播放"
                visual -> "已允许部分照片和视频，可点击补充完整授权"
                else -> "用于保存/读取下载视频、缓存媒体与相册二维码"
            }),
            PermissionStatus(PERM_MEDIA_AUDIO, "音乐和音频权限", audio,
                if (audio) "已允许访问本地音频，支持音频缓存与离线音乐播放" else "用于离线音频缓存与本地音乐播放"),
            PermissionStatus(PERM_FILES, "下载与本地文件目录", files,
                if (files) "已就绪，支持下载服务、缓存与本地文件目录授权" else "授权媒体权限或选择存储目录以启用下载与缓存服务"),
            PermissionStatus(PERM_BATTERY, "电池优化白名单", battery,
                if (battery) "已忽略电池优化，后台联动与下载更稳定" else "建议设为无限制，避免后台被省电策略清理"),
            PermissionStatus(PERM_CAMERA, "相机权限", camera,
                if (camera) "用于扫描仓库与电脑联动二维码" else "未允许，无法使用相机扫码"),
            PermissionStatus(PERM_BLUETOOTH, "蓝牙权限", bluetooth,
                if (bluetooth) "用于电脑联动蓝牙通道" else "未允许，蓝牙联动不可用；局域网与数据线不受影响"),
            PermissionStatus(PERM_LOCAL_NETWORK, "局域网权限", local,
                if (local) "允许访问本机局域网中的媒体与联动设备" else "Android 16+ 需要允许本地网络访问"),
            PermissionStatus(PERM_OVERLAY, "悬浮窗权限", overlay,
                if (overlay) "已允许在其他应用上层显示" else "可选，用于部分悬浮播放场景"),
            PermissionStatus(PERM_INSTALL, "安装未知应用", install,
                if (install) "已允许安装应用更新" else "需要允许安装来源，才能更新离线安装包")
        )
    }

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** True when this device can show the authorization completion Heads-Up banner. */
    fun notificationPermissionGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) granted(context, Manifest.permission.POST_NOTIFICATIONS) else true

    /** Best-effort bring-back after a first-party client confirms authorization in the background. */
    fun returnToApp(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val intent = Intent(app, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val viaPending = runCatching {
            val pending = PendingIntent.getActivity(app, AUTH_RETURN_REQUEST, Intent(intent),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            pending.send()
            true
        }.getOrDefault(false)
        val viaActivity = runCatching {
            app.startActivity(Intent(intent))
            true
        }.getOrDefault(false)
        return viaPending || viaActivity
    }

    /** Light haptic cue for completed authorization; safely ignored on devices without a vibrator. */
    fun vibrateAuthComplete(context: Context) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else
                context.getSystemService(Vibrator::class.java)
            if (vibrator?.hasVibrator() == true) {
                val effect = VibrationEffect.createOneShot(60L, VibrationEffect.DEFAULT_AMPLITUDE)
                vibrator.vibrate(effect)
            }
        }
    }

    private const val AUTH_RETURN_REQUEST = 41770

    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun openFallback(context: Context, primary: Intent, fallback: Intent = appDetails(context)): Boolean =
        launch(context, primary) || launch(context, fallback)

    fun appDetails(context: Context): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}")).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
    }

    fun openAutoStart(context: Context): Boolean {
        val candidates = listOf(
            ComponentName(MIUI_SECURITY, "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName(MIUI_SECURITY, "com.miui.permcenter.autostart.AutoStartActivity")
        )
        for (component in candidates) {
            if (launch(context, Intent().setComponent(component))) return true
        }
        return launch(context, appDetails(context))
    }

    fun openPermissionsEditor(context: Context): Boolean {
        val intent = Intent().setComponent(
            ComponentName(MIUI_SECURITY, "com.miui.permcenter.permissions.PermissionsEditorActivity")).apply {
            putExtra("extra_pkgname", context.packageName)
            putExtra("package_name", context.packageName)
            putExtra("packageName", context.packageName)
        }
        return openFallback(context, intent)
    }

    fun openBatterySettings(context: Context): Boolean {
        val label = runCatching {
            context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        }.getOrDefault(context.packageName)
        val hyperBg = Intent("miui.intent.action.MANAGER_BACKGROUND").apply {
            setComponent(ComponentName(MIUI_SECURITY, "com.miui.permcenter.privacymanager.AppBackgroundManagerActivity"))
            putExtra("package_name", context.packageName)
            putExtra("extra_pkgname", context.packageName)
            putExtra("package_label", label)
        }
        if (launch(context, hyperBg)) return true
        val miui = Intent().setComponent(
            ComponentName(MIUI_POWER, "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")).apply {
            putExtra("package_name", context.packageName)
            putExtra("package_label", label)
        }
        if (launch(context, miui)) return true
        val standard = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        return openFallback(context, standard)
    }

    fun openNotificationSettings(context: Context, channel: String? = null): Boolean {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            putExtra("android.provider.extra.APP_PACKAGE", context.packageName)
            if (channel != null) putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        }
        return openFallback(context, intent)
    }

    fun openOverlaySettings(context: Context): Boolean = openFallback(context,
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))

    fun openInstallSettings(context: Context): Boolean = openFallback(context,
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))

    /** Opens HyperOS / MIUI app permissions editor so users can enable "后台弹出界面" for instant return after client auth. */
    fun openBackgroundStartSettings(context: Context): Boolean = openPermissionsEditor(context)

    fun openCameraSettings(context: Context): Boolean = openPermissionsEditor(context)
    fun openBluetoothSettings(context: Context): Boolean =
        openFallback(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    fun openLocalNetworkSettings(context: Context): Boolean = openPermissionsEditor(context)

    fun openPermission(context: Context, key: String): Boolean = when (key) {
        PERM_NOTIFICATION, PERM_PROMOTED -> openNotificationSettings(context)
        PERM_FOCUS, PERM_CAMERA, PERM_BLUETOOTH, PERM_LOCAL_NETWORK,
        PERM_MEDIA_VISUAL, PERM_MEDIA_AUDIO, PERM_FILES -> openPermissionsEditor(context)
        PERM_BATTERY -> openBatterySettings(context)
        PERM_OVERLAY -> openOverlaySettings(context)
        PERM_INSTALL -> openInstallSettings(context)
        else -> licenseOrDetails(context)
    }

    private fun licenseOrDetails(context: Context): Boolean = launch(context, appDetails(context))

    /** One-tap widget pinning; returns provider simple names that were accepted by the launcher. */
    fun pinWidgets(context: Context, both: Boolean = true): List<Pair<String, Boolean>> {
        if (Build.VERSION.SDK_INT < 26) return emptyList()
        val manager = AppWidgetManager.getInstance(context) ?: return emptyList()
        val supported = runCatching { manager.isRequestPinAppWidgetSupported }.getOrDefault(false)
        if (!supported) return listOf(
            ContinueWatchingWidgetProvider::class.java.simpleName to false,
            CinemaHubWidgetProvider::class.java.simpleName to false
        )
        val providers = if (both) listOf(ContinueWatchingWidgetProvider::class.java, CinemaHubWidgetProvider::class.java)
        else listOf(ContinueWatchingWidgetProvider::class.java)
        return providers.map { type ->
            val ok = runCatching {
                manager.requestPinAppWidget(ComponentName(context, type), null, null)
            }.getOrDefault(false)
            type.simpleName to ok
        }
    }

    fun pinContinueWidget(context: Context): Boolean = pinWidgets(context, both = false).firstOrNull()?.second == true

    fun pinHubWidget(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        val manager = AppWidgetManager.getInstance(context) ?: return false
        return runCatching {
            if (!manager.isRequestPinAppWidgetSupported) false
            else manager.requestPinAppWidget(ComponentName(context, CinemaHubWidgetProvider::class.java), null, null)
        }.getOrDefault(false)
    }

    fun openLinkState(context: Context): String = property("ro.mi.os.version.name")
}
