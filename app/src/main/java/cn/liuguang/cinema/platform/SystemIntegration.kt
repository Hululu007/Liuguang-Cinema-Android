package cn.liuguang.cinema.platform

import android.Manifest
import android.app.NotificationManager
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
            else -> "Android $android"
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

    fun focusCapabilityDetail(xiaomi: Boolean, allowed: Boolean?): String = when {
        !xiaomi -> "非小米设备，不适用澎湃OS 焦点协议；使用系统通知"
        allowed == true -> "焦点接口返回允许；是否展示超级岛仍由系统版本、机型与通知条件决定"
        allowed == false -> "焦点接口返回未允许；可在系统通知设置中检查"
        else -> "未能读取焦点许可，不能据此判断超级岛支持；请在系统设置中核对"
    }

    fun promotedCapabilityDetail(sdk: Int, allowed: Boolean?): String = when {
        sdk < 36 -> "当前低于 Android 16（API 36），使用标准通知"
        allowed == true -> "系统允许申请实时通知；每条通知能否提升及其样式由系统决定"
        allowed == false -> "系统未允许实时通知；可检查通知设置，标准通知不受此项替代"
        else -> "未能读取实时通知许可，请在系统通知设置中核对"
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
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun mediaAudioPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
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
        PERM_LOCAL_NETWORK -> if (Build.VERSION.SDK_INT >= 37) arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK) else emptyArray()
        PERM_BLUETOOTH -> if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()
        PERM_MEDIA_VISUAL -> mediaVisualPermissions()
        PERM_MEDIA_AUDIO -> mediaAudioPermissions()
        PERM_FILES -> emptyArray() // Persist only a folder selected through OpenDocumentTree.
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
            PermissionStatus(PERM_FOCUS, "超级岛 / 焦点通知", focus == true, focusCapabilityDetail(isXiaomi(context), focus)),
            PermissionStatus(PERM_PROMOTED, "Android 16+ 实时通知", promoted == true,
                promotedCapabilityDetail(Build.VERSION.SDK_INT, promoted)),
            PermissionStatus(PERM_MEDIA_VISUAL, "照片和视频权限", visual, when {
                fullVisual -> "已允许访问照片和视频，用于离线缓存、相册二维码与本地播放"
                visual -> "已允许部分照片和视频，可点击补充完整授权"
                else -> "可按需读取照片与视频，也可单独打开媒体文件"
            }),
            PermissionStatus(PERM_MEDIA_AUDIO, "音乐和音频权限", audio,
                if (audio) "已允许访问本地音频，支持音频缓存与离线音乐播放" else "按需读取本机音乐，也可单独选择音频文件"),
            PermissionStatus(PERM_FILES, "下载与本地文件目录", files,
                if (files) "可访问已授权的文件或目录。应用内缓存独立保存。" else "需要导出或访问外部文件时再选择目录。应用内下载和缓存可以直接使用。"),
            PermissionStatus(PERM_BATTERY, "电池优化白名单", battery,
                if (battery) "已忽略电池优化，后台联动与下载更稳定" else "建议设为无限制，避免后台被省电策略清理"),
            PermissionStatus(PERM_CAMERA, "相机权限", camera,
                if (camera) "用于扫描仓库与电脑联动二维码" else "未允许，无法使用相机扫码"),
            PermissionStatus(PERM_BLUETOOTH, "蓝牙权限", bluetooth,
                if (bluetooth) "用于电脑联动蓝牙通道" else "未允许，蓝牙联动不可用；局域网与数据线不受影响"),
            PermissionStatus(PERM_LOCAL_NETWORK, "局域网权限", local,
                if (local) "允许访问本机局域网中的媒体与联动设备" else "使用投屏、局域网推送或网络媒体库时再授权"),
            PermissionStatus(PERM_OVERLAY, "悬浮窗权限", overlay,
                if (overlay) "已允许在其他应用上层显示" else "应用内小窗、系统画中画和通知均无需此权限"),
            PermissionStatus(PERM_INSTALL, "安装未知应用", install,
                if (install) "已允许安装应用更新" else "需要允许安装来源，才能更新离线安装包")
        )
    }

    private fun granted(context: Context, permission: String): Boolean =
        runCatching { ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** True when this device can show the authorization completion Heads-Up banner. */
    fun notificationPermissionGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) granted(context, Manifest.permission.POST_NOTIFICATIONS) else true

    /** Best-effort bring-back after a first-party client confirms authorization in the background. */
    fun returnToApp(context: Context, host: android.app.Activity? = null): Boolean {
        val app = context.applicationContext ?: context
        // Ask Android to resume this specific task if the client opened a separate task.
        // Never foreground another client, a stale task or the lock screen.
        if (host != null && !host.isFinishing && !host.isDestroyed) {
            if (app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) return false
            val task = runCatching {
                app.getSystemService(android.app.ActivityManager::class.java)?.appTasks?.firstOrNull { task ->
                    val info = task.taskInfo ?: return@firstOrNull false
                    @Suppress("DEPRECATION")
                    val id = if (Build.VERSION.SDK_INT >= 29) info.taskId else info.id
                    id == host.taskId && info.topActivity?.packageName == app.packageName
                }
            }.getOrNull()
            if (task != null) return runCatching {
                task.moveToFront()
                AuthorizationService.trace(context,"resume_task")
                true
            }.getOrDefault(false)
        }
        val intent = Intent(app, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        // Android can silently defer a background launch. A successfully sent
        // intent is not proof that the app is visible. Keep the notification until onResume.
        return runCatching { app.startActivity(intent); true }.getOrDefault(false)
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


    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    // TV firmware can expose a settings activity that refuses the launch. Attempt
    // only the user-approved settings surfaces, ending at the device settings hub.
    internal fun <T> firstAvailable(choices: List<T>, open: (T)->Boolean): Boolean {
        for (choice in choices) {
            try { if (open(choice)) return true }
            catch (_: RuntimeException) { /* Removed, vendor-restricted or unsupported activity. */ }
        }
        return false
    }
    private fun openFallback(context: Context, primary: Intent? = null): Boolean {
        val choices=listOfNotNull(primary,appDetails(context),Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS))
        return firstAvailable(choices) { launch(context,it) }
    }
    fun openApplicationSettings(context: Context): Boolean = openFallback(context)
    fun hasDeviceFeature(context: Context, feature: String): Boolean? =
        runCatching { context.packageManager.hasSystemFeature(feature) }.getOrNull()
    fun unsupported(context: Context, key: String): String? = when {
        key==PERM_CAMERA && hasDeviceFeature(context,PackageManager.FEATURE_CAMERA_ANY)==false ->
            "设备没有报告相机。可用手机扫码推送，也可以直接输入地址或配对串。"
        key==PERM_BLUETOOTH && hasDeviceFeature(context,PackageManager.FEATURE_BLUETOOTH)==false ->
            "设备没有报告蓝牙。可改用局域网或数据线联动。"
        else -> null
    }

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
        return openApplicationSettings(context)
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
        val intent = Intent(if (channel != null) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
            else Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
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
        else -> openApplicationSettings(context)
    }

    /** One-tap widget pinning; returns provider simple names that were accepted by the launcher. */
    fun pinWidgets(context: Context, both: Boolean = true): List<Pair<String, Boolean>> {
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
        val manager = AppWidgetManager.getInstance(context) ?: return false
        return runCatching {
            if (!manager.isRequestPinAppWidgetSupported) false
            else manager.requestPinAppWidget(ComponentName(context, CinemaHubWidgetProvider::class.java), null, null)
        }.getOrDefault(false)
    }

    fun openLinkState(context: Context): String = property("ro.mi.os.version.name")
}
