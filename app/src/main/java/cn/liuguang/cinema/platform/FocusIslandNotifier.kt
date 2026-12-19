package cn.liuguang.cinema.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Creates the app's notification channels (including silent high-priority Live Island channel)
 * and publishes real HyperOS Super Island + Android 16/17 Promoted Ongoing Live Updates. */
object NotificationChannels {
    const val MEDIA = "media_playback"
    const val LINK = "site_link"
    const val DOWNLOADS = "downloads"
    const val UPDATES = "updates"
    /** Existing silent high-importance channel; promotion and island placement are system decisions. */
    const val LIVE_ISLAND = "live_island_v2"
    /** Existing high-importance channel for authorization return; a heads-up banner is not guaranteed. */
    const val AUTH = "auth_complete"
    const val AUTH_PENDING = "auth_waiting"
    val all = listOf(MEDIA, LINK, DOWNLOADS, UPDATES, LIVE_ISLAND, AUTH_PENDING, AUTH)

    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.createNotificationChannel(NotificationChannel(MEDIA, "媒体播放", NotificationManager.IMPORTANCE_LOW).apply {
                description = "媒体会话播放控制"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
            manager.createNotificationChannel(NotificationChannel(LINK, "站点解析深度联动", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "电脑联动状态，静默提醒"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
            manager.createNotificationChannel(NotificationChannel(DOWNLOADS, "离线下载", NotificationManager.IMPORTANCE_LOW).apply {
                description = "离线下载与传输进度"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
            manager.createNotificationChannel(NotificationChannel(UPDATES, "版本更新", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "应用与组件更新提示"
            })
            manager.createNotificationChannel(NotificationChannel(LIVE_ISLAND, "超级岛与实时状态", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "离线下载、电脑联动与授权返回实况胶囊（静默无震动）"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
            manager.createNotificationChannel(NotificationChannel(AUTH_PENDING, "正在授权", NotificationManager.IMPORTANCE_LOW).apply {
                description = "等待客户端确认时显示进度，点按可返回"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
            manager.createNotificationChannel(NotificationChannel(AUTH, "授权完成提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "网盘与 B 站授权成功、失败或过期时显示提醒，点按可返回流光影院"
                setShowBadge(true)
                enableVibration(false)
            })
        }
    }
}

data class FocusPayload(
    val id: String,
    val channel: String = NotificationChannels.LIVE_ISLAND,
    val title: String,
    val content: String,
    val state: String = "",
    val progress: Int = -1,
    val progressMax: Int = 100,
    val smallText: String = "",
    val shareTitle: String = "",
    val shareContent: String = "",
    val shareText: String = "",
    val indeterminate: Boolean = false,
    val floatOnUpdate: Boolean = false
)

object FocusIslandNotifier {
    const val MAX_JSON_BYTES = 3072
    const val EXTRA_PARAM = "miui.focus.param"
    const val EXTRA_PICS = "miui.focus.pics"
    const val PREF_KEY = "platform.superIsland"
    const val PLAYBACK_ISLAND_ID = 41766
    const val DOWNLOAD_ISLAND_ID = 41767
    const val PREVIEW_ISLAND_ID = 41768
    const val AUTH_ISLAND_ID = 41769
    private const val DEFAULT_PACKAGE = "cn.liuguang.cinema"

    @Volatile private var previewJob: Job? = null
    /** Synthetic demo progress only; never evidence that the system displayed or promoted a notification. */
    val previewProgress = MutableStateFlow(-1)

    /** Classic dark brand tokens; OEMs remain free to render their own accents and controls. */
    enum class Tone(val hex: String) {
        ACTION("#FF7464"), CONNECTION("#A2BCFF"), COMPLETE("#6AD9B8"), NEUTRAL("#B6BDC9");
        val argb: Int get() = (0xff000000L or hex.drop(1).toLong(16)).toInt()
    }

    fun tone(payload: FocusPayload): Tone = when {
        payload.id == "auth_done" || payload.state in setOf("已完成", "演示结束") -> Tone.COMPLETE
        payload.state.contains("暂停") || payload.state in setOf("未连接", "需要授权", "配对未完成") -> Tone.NEUTRAL
        payload.id == "site_link" -> Tone.CONNECTION
        else -> Tone.ACTION
    }

    fun isEnabled(store: Vault?): Boolean = store?.flag(PREF_KEY, true) ?: true

    fun percent(payload: FocusPayload): Int {
        if (payload.indeterminate || payload.progress < 0 || payload.progressMax <= 0) return -1
        return (payload.progress.toLong() * 100L / payload.progressMax).coerceIn(0, 100).toInt()
    }

    /** Formats concise pill text (<= 11 chars) displayed directly inside the HyperOS Super Island capsule. */
    fun pillText(payload: FocusPayload): String {
        val raw = payload.smallText.ifBlank {
            val pct = percent(payload)
            when {
                pct >= 0 && payload.state.isNotBlank() -> "${payload.state} $pct%"
                pct >= 0 -> "$pct%"
                payload.state.isNotBlank() -> payload.state
                else -> payload.title
            }
        }
        return clipped(CinemaShare.sanitizeText(raw, 32), 11).ifBlank { "流光影院" }
    }

    /**
     * JSON payload stored in notification extra `miui.focus.param`.
     * Includes param_v2/baseInfo/progressInfo/param_island and never exceeds 3072 UTF-8 bytes.
     */
    fun buildParamJson(payload: FocusPayload, packageName: String = DEFAULT_PACKAGE): String {
        val title = CinemaShare.sanitizeText(payload.title, 120).ifBlank { "流光影院" }
        val content = CinemaShare.sanitizeText(payload.content, 180)
        val state = CinemaShare.sanitizeText(payload.state, 24)
        val shareTitle = CinemaShare.sanitizeText(payload.shareTitle, 80)
        val shareContent = CinemaShare.sanitizeText(payload.shareContent, 160)
        val shareText = CinemaShare.sanitizeText(payload.shareText, 200)
        val small = pillText(payload)
        val progress = percent(payload)
        val pkg = packageName.takeIf { it.matches(Regex("[a-zA-Z0-9._]{3,128}")) } ?: DEFAULT_PACKAGE
        // Protocol identifiers are not user-facing text. Bound them as well as titles: JSON escaping
        // and the duplicated legacy/v2 sections must fit Xiaomi's UTF-8 byte budget.
        val id = payload.id.takeIf { it.matches(Regex("[a-zA-Z0-9._-]{1,48}")) } ?: "status"
        val channel = payload.channel.takeIf { it.matches(Regex("[a-zA-Z0-9._-]{1,64}")) }
            ?: NotificationChannels.LIVE_ISLAND
        val accent = tone(payload).hex
        fun build(titleLimit: Int, contentLimit: Int, shareLimit: Int): JSONObject {
            val base = JSONObject()
                .put("title", clipped(title, titleLimit))
                .put("content", clipped(content, contentLimit))
                .put("subTitle", state)
                .put("packageName", pkg)
                .put("notifyId", id)
                .put("bizType", 1)
                .put("channelId", channel)
            val progressInfo = JSONObject()
                .put("progress", progress.coerceAtLeast(0))
                .put("max", 100)
                .put("show", progress >= 0)
                .put("colorProgress", accent)
                .put("colorProgressEnd", accent)
            val big = JSONObject()
                .put("title", clipped(title, titleLimit))
                .put("content", clipped(content, contentLimit))
                .put("state", state)
                .put("progress", progress)
                .put("progressMax", 100)
                .put("icon", "miui.focus.pic_app")
                .put("imageTextInfoLeft", JSONObject()
                    .put("type", 1)
                    .put("picInfo", JSONObject().put("type", 1).put("pic", "miui.focus.pic_app"))
                    .put("textInfo", JSONObject()
                        .put("title", clipped(title, titleLimit))
                        .put("content", clipped(content, contentLimit))))
                .put("textInfo", JSONObject()
                    .put("title", clipped(small, 16))
                    .put("content", clipped(state, 16)))
                .put("action", "open")
            val smallArea = JSONObject()
                .put("title", clipped(title, 24))
                .put("text", clipped(small, 16))
                .put("icon", "miui.focus.pic_app")
                .put("picInfo", JSONObject().put("type", 1).put("pic", "miui.focus.pic_app"))
                .put("combinePicInfo", JSONObject()
                    .put("picInfo", JSONObject().put("type", 1).put("pic", "miui.focus.pic_app"))
                    .put("progressInfo", JSONObject().put("progress", progress.coerceAtLeast(0))
                        .put("show", progress >= 0).put("colorReach", accent)))
                .put("action", "open")
            val share = JSONObject()
                .put("pic", "miui.focus.pic_share")
                .put("title", clipped(shareTitle, shareLimit))
                .put("content", clipped(shareContent, shareLimit))
                .put("shareContent", clipped(shareText, shareLimit))
                .put("text", clipped(shareText, shareLimit))
                .put("mimeType", "text/plain")
                .put("uri", "")
            val island = JSONObject()
                .put("islandProperty", 1)
                .put("bigIslandArea", big)
                .put("smallIslandArea", smallArea)
                .put("shareData", share)
            val v2 = JSONObject()
                .put("protocol", 1)
                .put("business", id)
                .put("updatable", true)
                .put("enableFloat", payload.floatOnUpdate)
                .put("islandFirstFloat", payload.floatOnUpdate)
                .put("ticker", clipped(if (content.isNotBlank()) "$title · $content" else title, 48))
                .put("aodTitle", clipped(title, 32))
                .put("aodPic", "miui.focus.pic_app")
                .put("baseInfo", base)
                .put("progressInfo", progressInfo)
                .put("param_island", island)
            return JSONObject()
                .put("param_v2", v2)
                .put("baseInfo", base)
                .put("progressInfo", progressInfo)
                .put("param_island", island)
        }
        val attempts = listOf(
            Triple(80, 120, 80), Triple(64, 80, 48), Triple(48, 48, 32),
            Triple(32, 32, 18), Triple(18, 18, 8), Triple(4, 4, 0)
        )
        for ((titleLimit, contentLimit, shareLimit) in attempts) {
            val candidate = build(titleLimit, contentLimit, shareLimit).toString()
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) return candidate
        }
        // Pathological escaped metadata: keep the essential native protocol, not an oversized extra.
        val base = build(4, 4, 0).getJSONObject("baseInfo")
        val info = JSONObject().put("progress", progress.coerceAtLeast(0)).put("max", 100)
            .put("show", progress >= 0).put("colorProgress", accent).put("colorProgressEnd", accent)
        val island = JSONObject()
            .put("islandProperty", 1)
            .put("bigIslandArea", JSONObject().put("title", clipped(title, 4)).put("state", clipped(state, 8))
                .put("icon", "miui.focus.pic_app").put("action", "open"))
            .put("smallIslandArea", JSONObject().put("text", small).put("icon", "miui.focus.pic_app").put("action", "open"))
            .put("shareData", JSONObject())
        val v2 = JSONObject().put("protocol", 1).put("business", id).put("updatable", true)
            .put("enableFloat", payload.floatOnUpdate).put("islandFirstFloat", payload.floatOnUpdate)
            .put("baseInfo", base).put("progressInfo", info).put("param_island", island)
        return JSONObject().put("param_v2", v2).put("baseInfo", base)
            .put("progressInfo", info).put("param_island", island).toString()
    }

    private fun clipped(value: String, limit: Int): String {
        if (limit <= 0) return ""
        if (value.length <= limit) return value
        var end = limit - 1
        if (end > 0 && value[end - 1].isHighSurrogate()) end--
        return value.take(end).trimEnd() + "…"
    }

    fun buildParamBundle(json: String): Bundle = Bundle().apply {
        putString("param_v2", json)
        runCatching { JSONObject(json).getJSONObject("param_v2") }.getOrNull()?.let { v2 ->
            val island = v2.optJSONObject("param_island")
            putString("baseInfo", v2.optJSONObject("baseInfo")?.toString().orEmpty())
            putString("progressInfo", v2.optJSONObject("progressInfo")?.toString().orEmpty())
            putString("param_island", island?.toString().orEmpty())
        }
    }

    @Volatile private var cachedIcon: Bitmap? = null

    fun pics(context: Context): Bundle {
        val icon = cachedIcon ?: runCatching {
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            // The same monochrome brand contour as native media notifications and the settings
            // preview; transparent surround rather than a second, cyan play-button identity.
            val drawable = context.getDrawable(R.drawable.notification) ?: return@runCatching null
            drawable.setBounds(4, 4, 92, 92)
            drawable.draw(Canvas(bitmap))
            bitmap
        }.getOrNull()?.also { cachedIcon = it }
        val iconObj = runCatching {
            if (icon != null) Icon.createWithBitmap(icon) else Icon.createWithResource(context, R.drawable.notification)
        }.getOrNull()
        return Bundle().apply {
            if (iconObj != null) {
                putParcelable("miui.focus.pic_app", iconObj)
                putParcelable("miui.focus.pic_share", iconObj)
            }
            if (icon != null) {
                putParcelable("small", icon)
                putParcelable("big", icon)
                putParcelable("icon", icon)
            }
        }
    }

    /** Attaches HyperOS Super Island JSON + Android 16/17 Promoted Ongoing ProgressStyle & shortCriticalText. */
    fun apply(context: Context, builder: Notification.Builder, payload: FocusPayload, useProgressStyle: Boolean = false) {
        runCatching {
            NotificationChannels.ensure(context)
            val json = buildParamJson(payload, context.packageName)
            builder.addExtras(Bundle().apply {
                putString(EXTRA_PARAM, json)
                putBundle(EXTRA_PICS, pics(context))
            })
            val pct = percent(payload)
            val accent = tone(payload).argb
            // Accent only: do not colorize the background or replace the system's template.
            builder.setColor(accent)
            if (Build.VERSION.SDK_INT >= 36) {
                runCatching {
                    builder.setShortCriticalText(pillText(payload))
                }
                if (useProgressStyle && (pct >= 0 || payload.indeterminate)) {
                    runCatching {
                        val style = Notification.ProgressStyle()
                        if (payload.indeterminate || pct < 0) {
                            style.setProgressIndeterminate(true)
                        } else {
                            style.setProgress(pct)
                            style.addProgressSegment(Notification.ProgressStyle.Segment(100).setColor(accent))
                        }
                        builder.setStyle(style)
                    }
                }
                runCatching {
                    Notification.Builder::class.java
                        .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                        .invoke(builder, true)
                }
            } else if (useProgressStyle && (pct >= 0 || payload.indeterminate)) {
                builder.setProgress(100, pct.coerceAtLeast(0), payload.indeterminate || pct < 0)
            }
        }
    }

    fun augment(context: Context, notification: Notification, payload: FocusPayload,
                shareAction: PendingIntent? = null): Notification = runCatching {
        val builder = Notification.Builder.recoverBuilder(context, notification)
        if (shareAction != null && notification.actions?.none { it.title?.toString() == "分享" } != false) {
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.notification), "分享", shareAction).build())
        }
        apply(context, builder, payload, useProgressStyle = false)
        builder.build()
    }.getOrDefault(notification)

    fun cancelPlaybackIsland(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(PLAYBACK_ISLAND_ID) }
    }

    /** Publishes or updates the live download Super Island capsule. Auto-clears when idle. */
    fun updateDownloadIsland(context: Context, store: Vault?, title: String, done: Long, total: Long, active: Boolean, paused: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!active || !isEnabled(store)) {
            manager.cancel(DOWNLOAD_ISLAND_ID)
            return
        }
        runCatching {
            NotificationChannels.ensure(context)
            val payload = downloadPayload(title, done, total, paused)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(context, 66,
                Intent(context, MainActivity::class.java).setAction("widget_open")
                    .putExtra("widget_target", "downloads")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
            val toggle = PendingIntent.getService(context, 67,
                Intent(context, cn.liuguang.cinema.player.TransferService::class.java)
                    .setAction(if (paused) "island_resume" else "island_pause"), flags)
            val builder = Notification.Builder(context, NotificationChannels.LIVE_ISLAND)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(payload.title)
                .setContentText(payload.content)
                .setSubText(payload.state)
                .setContentIntent(open)
                .setOngoing(!paused && payload.state != "已完成")
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
            if (payload.state != "已完成")
                builder.addAction(Notification.Action.Builder(null, if (paused) "继续下载" else "暂停下载", toggle).build())
            apply(context, builder, payload, useProgressStyle = true)
            manager.notify(DOWNLOAD_ISLAND_ID, builder.build())
        }
    }

    fun cancelDownloadIsland(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(DOWNLOAD_ISLAND_ID) }
    }

    fun showAuthCompleteIsland(context: Context, store: Vault?, clientName: String) =
        showAuthResult(context,store,authCompletePayload(clientName))

    fun showAuthFailureIsland(context: Context, store: Vault?, clientName: String, expired: Boolean = false) =
        showAuthResult(context,store,authFailurePayload(clientName,expired))

    /** A repository's own challenge is not proof of an account in the local vault. */
    internal fun showSiteResult(context: Context, store: Vault, client: LoginSite, state: SiteResult) =
        showAuthResult(context,store,sitePayload(client,state))

    enum class SiteResult(val label: String) {
        SUCCESS("站点确认完成"), FAILED("站点确认失败"), EXPIRED("站点二维码已过期"), CHECK("请查看站点结果")
    }

    internal fun sitePayload(client: LoginSite,state: SiteResult): FocusPayload = FocusPayload(
        id = if (state == SiteResult.SUCCESS) "auth_done" else "auth_result",
        channel = NotificationChannels.AUTH, title = "${client.clientName} · ${state.label}",
        content = "点按返回流光影院，查看站点提示",state = state.label,smallText = state.label,
        floatOnUpdate = true
    )

    /** One notification, enhanced where available. Never send account data or arbitrary server errors. */
    private fun showAuthResult(context: Context, store: Vault?, payload: FocusPayload) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (store?.flag("private") == true) {
            cancelAuthCompleteIsland(context)
            return
        }
        runCatching {
            NotificationChannels.ensure(context)
            if (!manager.areNotificationsEnabled() ||
                manager.getNotificationChannel(NotificationChannels.AUTH)?.importance == NotificationManager.IMPORTANCE_NONE) {
                AuthorizationService.trace(context,"notification_unavailable")
                return
            }
            val success = payload.id == "auth_done"
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(context,69,
                Intent(context,MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                flags)
            fun post(enhanced: Boolean) {
                val builder = Notification.Builder(context,NotificationChannels.AUTH)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(payload.title)
                    .setContentText(payload.content)
                    .setSubText(payload.state)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(false)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setTimeoutAfter(120_000)
                    .setColor(tone(payload).argb)
                    .setCategory(if (success) Notification.CATEGORY_STATUS else Notification.CATEGORY_ERROR)
                    .addAction(Notification.Action.Builder(null,if (success) "返回流光影院" else "返回重试",open).build())
                if (enhanced) apply(context,builder,payload,useProgressStyle=false)
                manager.notify(AUTH_ISLAND_ID,builder.build())
            }
            if (!isEnabled(store) || runCatching { post(true) }.isFailure) post(false)
            AuthorizationService.trace(context,if (success) "completed_notification" else "failed_notification")
        }.onFailure { AuthorizationService.trace(context,"notification_unavailable") }
    }

    fun cancelAuthCompleteIsland(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(AUTH_ISLAND_ID) }
    }

    private var previewGeneration = 0L

    /** Sends explicitly synthetic notifications, not a measurement of OEM rendering or promotion. */
    @Synchronized
    fun startLivePreview(context: Context, scope: CoroutineScope, onDone: () -> Unit = {},
                         onFailure: (String) -> Unit = {}) {
        val app = context.applicationContext ?: context
        val generation = ++previewGeneration
        previewJob?.cancel()
        previewJob = scope.launch {
            fun fail(message: String) = synchronized(this@FocusIslandNotifier) {
                if (generation == previewGeneration && isActive) onFailure(message)
            }
            val manager = app.getSystemService(NotificationManager::class.java)
            var completed = false
            try {
                if (manager == null || !SystemIntegration.notificationPermissionGranted(app)) {
                    fail("通知演示未发送，请检查通知权限")
                    return@launch
                }
                NotificationChannels.ensure(app)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val open = PendingIntent.getActivity(app, 68,
                    Intent(app, MainActivity::class.java).setAction("widget_open").putExtra("widget_target", "home")
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
                for ((index, pct) in listOf(18, 42, 68, 92, 100).withIndex()) {
                    synchronized(this@FocusIslandNotifier) {
                        if (!isActive || generation != previewGeneration) return@launch
                        val payload = previewPayload(pct).copy(floatOnUpdate = index == 0)
                        val builder = Notification.Builder(app, NotificationChannels.LIVE_ISLAND)
                            .setSmallIcon(R.drawable.notification)
                            .setContentTitle(payload.title)
                            .setContentText(payload.content)
                            .setSubText(payload.state)
                            .setContentIntent(open)
                            .setOngoing(pct < 100)
                            .setOnlyAlertOnce(index > 0)
                            .setCategory(Notification.CATEGORY_PROGRESS)
                        apply(app, builder, payload, useProgressStyle = true)
                        manager.notify(PREVIEW_ISLAND_ID, builder.build())
                        previewProgress.value = pct
                    }
                    delay(2200)
                }
                completed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                fail("通知演示未能发送，请检查系统通知设置")
            } finally {
                synchronized(this@FocusIslandNotifier) {
                    // A cancelled demo must not clear the progress/notification of its replacement.
                    if (generation == previewGeneration) {
                        previewProgress.value = -1
                        runCatching { manager?.cancel(PREVIEW_ISLAND_ID) }
                        if (isActive && completed) onDone()
                    }
                }
            }
        }
    }

    @Synchronized
    fun cancelLivePreview(context: Context) {
        previewGeneration++
        previewJob?.cancel()
        previewJob = null
        previewProgress.value = -1
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(PREVIEW_ISLAND_ID) }
    }

    fun previewPayload(progress: Int): FocusPayload {
        val pct = progress.coerceIn(0, 100)
        return FocusPayload(
            id = "preview", title = "流光影院 · 通知演示",
            content = "模拟进度 $pct% · 非真实播放或下载；实际显示请手动核对",
            state = if (pct < 100) "模拟进度" else "演示结束",
            progress = pct, smallText = if (pct < 100) "演示 $pct%" else "演示结束"
        )
    }

    fun authPendingPayload(clientName: String): FocusPayload {
        val client = CinemaShare.sanitizeText(clientName,24).ifBlank { "客户端" }
        return FocusPayload(id="auth_waiting", channel=NotificationChannels.AUTH_PENDING,
            title="正在等待${client}确认",content="正在核对授权状态，点按返回流光影院",
            state="等待确认",smallText="等待确认",indeterminate=true)
    }

    fun authFailurePayload(clientName: String, expired: Boolean): FocusPayload {
        val client = CinemaShare.sanitizeText(clientName,24).ifBlank { "客户端" }
        val state = if (expired) "二维码已过期" else "授权失败"
        return FocusPayload(
            id = "auth_failed", channel = NotificationChannels.AUTH, title = "$client · $state",
            content = if (expired) "点按返回流光影院，刷新二维码后重新授权" else "点按返回流光影院，查看原因并重试",
            state = state, smallText = state, floatOnUpdate = true
        )
    }

    fun authCompletePayload(clientName: String): FocusPayload {
        val client = CinemaShare.sanitizeText(clientName, 24).ifBlank { "客户端" }
        return FocusPayload(
            id = "auth_done", channel = NotificationChannels.AUTH, title = "$client · 授权完成",
            content = "无需再次确认，点按返回流光影院", state = "授权完成",
            smallText = "授权完成", floatOnUpdate = true
        )
    }

    fun playbackPayload(item: Playback?, playing: Boolean, position: Long, duration: Long): FocusPayload {
        val film = item?.film
        val title = CinemaShare.sanitizeText(film?.name, 80).ifBlank { "流光影院" }
        val episode = CinemaShare.sanitizeText(item?.episode?.name, 48)
        val casting = item?.cast != null
        val state = when {
            item == null -> "准备播放"
            casting -> if (playing) "正在接收投屏" else "投屏已暂停"
            item.live -> if (playing) "正在直播" else "已暂停"
            playing -> "正在播放"
            else -> "已暂停"
        }
        val pct = if (item != null && !item.live && duration > 0)
            ((position.coerceIn(0L, duration).toDouble() / duration) * 100.0).toInt().coerceIn(0, 100) else -1
        val pill = when {
            item == null -> "流光影院"
            casting && !playing -> if (pct >= 0) "投屏暂停 $pct%" else "投屏暂停"
            casting -> if (pct >= 0) "投屏 $pct%" else "投屏中"
            item.live -> if (playing) "直播中" else "直播暂停"
            pct >= 0 -> if (playing) "播放 $pct%" else "暂停 $pct%"
            else -> if (playing) "播放中" else "已暂停"
        }
        val content = buildList {
            if (episode.isNotBlank() && episode != title) add(episode)
            if (pct >= 0) add("${clock(position.coerceIn(0L, duration))} / ${clock(duration)}")
            else add(state)
        }.joinToString(" · ")
        val share = CinemaShare.notificationShareText(title, episode)
        return FocusPayload(
            id = "playback",
            channel = NotificationChannels.LIVE_ISLAND,
            title = title,
            content = content,
            state = state,
            progress = pct,
            progressMax = 100,
            smallText = pill,
            shareTitle = title,
            shareContent = share,
            shareText = share,
            indeterminate = item?.live == true
        )
    }

    private fun clock(milliseconds: Long): String {
        val seconds = milliseconds.coerceAtLeast(0L) / 1000L
        val minutes = seconds / 60L
        return if (minutes < 60) "${minutes.toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
        else "${minutes / 60}:${(minutes % 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"
    }

    fun linkPayload(connected: Boolean, status: String): FocusPayload {
        val safe = CinemaShare.sanitizeText(status, 120).ifBlank { if (connected) "已连接电脑" else "等待连接电脑" }
        val state = when {
            connected -> "已连接"
            safe.startsWith("配对未完成") -> "配对未完成"
            safe.startsWith("需要") -> "需要授权"
            safe.contains("正在切换连接方式") -> "切换线路"
            safe.startsWith("等待") -> "等待连接"
            safe.startsWith("正在") -> "正在连接"
            else -> "未连接"
        }
        return FocusPayload(
            id = "site_link",
            channel = NotificationChannels.LIVE_ISLAND,
            title = "电脑联动",
            content = safe,
            state = state,
            progress = -1,
            smallText = if (connected) "电脑已连接" else state,
            shareTitle = "流光影院",
            shareContent = "电脑与手机站点联动",
            shareText = "流光影院 · 电脑与手机站点联动",
            indeterminate = !connected && state in setOf("正在连接", "切换线路")
        )
    }

    fun downloadPayload(title: String, done: Long, total: Long, paused: Boolean = false): FocusPayload {
        val safe = CinemaShare.sanitizeText(title, 100).ifBlank { "离线下载" }
        val state = if (paused) "已暂停" else if (total > 0 && done >= total) "已完成" else "正在下载"
        val pct = if (total > 0) ((done.coerceIn(0L, total).toDouble() / total) * 100.0).toInt().coerceIn(0, 100) else -1
        val pill = when {
            paused -> if (pct >= 0) "暂停 $pct%" else "下载暂停"
            state == "已完成" -> "下载完成"
            pct >= 0 -> "下载 $pct%"
            else -> "下载中"
        }
        return FocusPayload(
            id = "downloads",
            channel = NotificationChannels.LIVE_ISLAND,
            title = safe,
            content = if (pct >= 0) "$state · $pct%" else state,
            state = state,
            progress = pct,
            progressMax = 100,
            smallText = pill,
            shareTitle = safe,
            shareContent = "流光影院离线下载",
            shareText = "《$safe》 · 流光影院离线下载",
            indeterminate = pct < 0 && !paused
        )
    }
}
