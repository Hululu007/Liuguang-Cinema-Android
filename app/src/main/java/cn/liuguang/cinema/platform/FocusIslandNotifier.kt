package cn.liuguang.cinema.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.player.PlaybackService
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
    /** Silent IMPORTANCE_HIGH channel required for Android 16+ Promoted Ongoing & HyperOS Super Island capsules. */
    const val LIVE_ISLAND = "live_island_v2"
    /** Dedicated high-importance channel so authorization completion always shows a Heads-Up banner. */
    const val AUTH = "auth_complete"
    val all = listOf(MEDIA, LINK, DOWNLOADS, UPDATES, LIVE_ISLAND)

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
                description = "播放进度、下载进度与电脑联动实况胶囊（静默无震动）"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
            manager.createNotificationChannel(NotificationChannel(AUTH, "授权完成提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "网盘与 B 站授权完成后的悬浮横幅，点击可一键返回流光影院"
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
    /** Live preview progress (-1 when idle, 0..100 while previewing) for in-app visual mirror. */
    val previewProgress = MutableStateFlow(-1)

    fun isEnabled(store: Vault?): Boolean = store?.flag(PREF_KEY, true) ?: true

    fun percent(payload: FocusPayload): Int {
        if (payload.progress < 0 || payload.progressMax <= 0) return -1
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
        return CinemaShare.sanitizeText(raw, 11).take(11).ifBlank { "流光影院" }
    }

    /**
     * JSON payload stored in notification extra `miui.focus.param`.
     * Includes param_v2/baseInfo/progressInfo/param_island and never exceeds 3072 UTF-8 bytes.
     */
    fun buildParamJson(payload: FocusPayload, packageName: String = DEFAULT_PACKAGE): String {
        val title = CinemaShare.sanitizeText(payload.title, 120).ifBlank { "流光影院" }
        val content = CinemaShare.sanitizeText(payload.content, 180)
        val state = CinemaShare.sanitizeText(payload.state, 48)
        val shareTitle = CinemaShare.sanitizeText(payload.shareTitle, 80)
        val shareContent = CinemaShare.sanitizeText(payload.shareContent, 160)
        val shareText = CinemaShare.sanitizeText(payload.shareText, 200)
        val small = pillText(payload)
        val progress = percent(payload)
        val pkg = packageName.takeIf { it.matches(Regex("[a-zA-Z0-9._]{3,128}")) } ?: DEFAULT_PACKAGE
        fun build(titleLimit: Int, contentLimit: Int, shareLimit: Int): JSONObject {
            val base = JSONObject()
                .put("title", clipped(title, titleLimit))
                .put("content", clipped(content, contentLimit))
                .put("subTitle", state)
                .put("packageName", pkg)
                .put("notifyId", payload.id)
                .put("bizType", 1)
                .put("channelId", payload.channel)
            val progressInfo = JSONObject()
                .put("progress", progress.coerceAtLeast(0))
                .put("max", 100)
                .put("show", progress >= 0)
                .put("colorProgress", "#72E4FF")
                .put("colorProgressEnd", "#FF6A53")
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
                    .put("progressInfo", JSONObject().put("progress", progress.coerceAtLeast(0)).put("colorReach", "#72E4FF")))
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
                .put("business", payload.id)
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
            120 to 160 to 160,
            96 to 120 to 120,
            72 to 80 to 80,
            48 to 48 to 48,
            32 to 32 to 32,
            18 to 18 to 18
        )
        for ((titleLimit, contentLimit) in attempts.map { it.first }) {
            val shareLimit = attempts.first { it.first.first == titleLimit }.first.second
            val candidate = build(titleLimit, contentLimit, shareLimit).toString()
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) return candidate
        }
        return build(4, 4, 4).toString()
    }

    private fun clipped(value: String, limit: Int): String =
        if (value.length <= limit) value else value.take(limit.coerceAtLeast(1)).trimEnd() + "…"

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
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(8, 21, 29))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(114, 228, 255) }
            canvas.drawCircle(48f, 48f, 26f, paint)
            paint.color = Color.WHITE
            val triangle = android.graphics.Path().apply {
                moveTo(41f, 34f)
                lineTo(65f, 48f)
                lineTo(41f, 62f)
                close()
            }
            canvas.drawPath(triangle, paint)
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
            if (Build.VERSION.SDK_INT >= 36) {
                runCatching {
                    builder.setShortCriticalText(pillText(payload))
                }
                if (useProgressStyle) {
                    runCatching {
                        val style = Notification.ProgressStyle()
                        if (payload.indeterminate || pct < 0) {
                            style.setProgressIndeterminate(true)
                        } else {
                            style.setProgress(pct)
                            style.addProgressSegment(Notification.ProgressStyle.Segment(100).setColor(Color.rgb(114, 228, 255)))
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

    /** Publishes a dedicated real-time Super Island / Android 16+ Live Update capsule for active playback. */
    fun updatePlaybackIsland(
        context: Context,
        store: Vault?,
        item: Playback?,
        playing: Boolean,
        position: Long,
        duration: Long,
        canNext: Boolean
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (item == null || !isEnabled(store) || store?.flag("private") == true) {
            manager.cancel(PLAYBACK_ISLAND_ID)
            return
        }
        runCatching {
            NotificationChannels.ensure(context)
            val payload = playbackPayload(item, playing, position, duration)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(context, 61,
                Intent(context, MainActivity::class.java).setAction("resume_playback")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
            val toggle = PendingIntent.getService(context, 62,
                Intent(context, PlaybackService::class.java).setAction("island_toggle"), flags)
            val share = PendingIntent.getActivity(context, 64,
                Intent(context, MainActivity::class.java).setAction("share_playback")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
            val builder = Notification.Builder(context, NotificationChannels.LIVE_ISLAND)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(CinemaShare.sanitizeText(payload.title, 80).ifBlank { "流光影院" })
                .setContentText(CinemaShare.sanitizeText(payload.content, 120))
                .setSubText(payload.state)
                .setContentIntent(open)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(Notification.Action.Builder(null, if (playing) "暂停" else "继续", toggle).build())
            if (canNext) {
                val next = PendingIntent.getService(context, 63,
                    Intent(context, PlaybackService::class.java).setAction("island_next"), flags)
                builder.addAction(Notification.Action.Builder(null, "下一集", next).build())
            }
            builder.addAction(Notification.Action.Builder(null, "分享", share).build())
            apply(context, builder, payload, useProgressStyle = true)
            manager.notify(PLAYBACK_ISLAND_ID, builder.build())
        }
    }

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
                .setOngoing(!paused)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(Notification.Action.Builder(null, if (paused) "继续下载" else "暂停下载", toggle).build())
            apply(context, builder, payload, useProgressStyle = true)
            manager.notify(DOWNLOAD_ISLAND_ID, builder.build())
        }
    }

    fun cancelDownloadIsland(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(DOWNLOAD_ISLAND_ID) }
    }

    /** Floating Super Island / heads-up return banner fired the instant cloud/Bili authorization completes in background. */
    fun showAuthCompleteIsland(context: Context, store: Vault?, clientName: String, accountName: String = "") {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            NotificationChannels.ensure(context)
            val cleanClient = CinemaShare.sanitizeText(clientName, 24).ifBlank { "客户端" }
            val cleanAccount = CinemaShare.sanitizeText(accountName, 40)
            val detail = if (cleanAccount.isNotBlank()) "账号 $cleanAccount 已验证 · 点此一键返回流光影院"
            else "授权已确认 · 点此一键返回流光影院"
            val payload = FocusPayload(
                id = "auth_done",
                channel = NotificationChannels.AUTH,
                title = "${cleanClient}授权成功",
                content = detail,
                state = "授权完成",
                progress = 100,
                progressMax = 100,
                smallText = "授权完成",
                shareTitle = "流光影院",
                shareContent = detail,
                shareText = detail,
                floatOnUpdate = true
            )
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(context, 69,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                flags)
            val builder = Notification.Builder(context, NotificationChannels.AUTH)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(payload.title)
                .setContentText(payload.content)
                .setSubText(payload.state)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .addAction(Notification.Action.Builder(null, "立即返回流光影院", open).build())
            apply(context, builder, payload, useProgressStyle = false)
            manager.notify(AUTH_ISLAND_ID, builder.build())
        }
    }

    fun cancelAuthCompleteIsland(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(AUTH_ISLAND_ID) }
    }

    /** Interactive live Super Island demo triggered from SystemAdapt so the user can verify real-time capsule rendering immediately. */
    fun startLivePreview(context: Context, scope: CoroutineScope, onDone: () -> Unit = {}) {
        val app = context.applicationContext ?: context
        previewJob?.cancel()
        previewJob = scope.launch {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return@launch
            NotificationChannels.ensure(app)
            val steps = listOf(
                18 to "播放中 18%",
                42 to "播放中 42%",
                68 to "播放中 68%",
                92 to "播放中 92%",
                100 to "演示完成"
            )
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(app, 68,
                Intent(app, MainActivity::class.java).setAction("widget_open").putExtra("widget_target", "home")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
            try {
                for ((index, pair) in steps.withIndex()) {
                    val (pct, pill) = pair
                    previewProgress.value = pct
                    val payload = FocusPayload(
                        id = "preview",
                        channel = NotificationChannels.LIVE_ISLAND,
                        title = "流光影院 · 超级岛实时演示",
                        content = if (pct < 100) "正在验证实况胶囊与进度同步 · $pct%" else "实况胶囊与进度更新正常",
                        state = if (pct < 100) "实时播放" else "已完成",
                        progress = pct,
                        progressMax = 100,
                        smallText = pill,
                        shareTitle = "流光影院",
                        shareContent = "超级岛与实况通知演示",
                        shareText = "流光影院 · 超级岛实时通知",
                        floatOnUpdate = index == 0
                    )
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
                    delay(2200)
                }
            } finally {
                previewProgress.value = -1
                runCatching { manager.cancel(PREVIEW_ISLAND_ID) }
                if (isActive) onDone()
            }
        }
    }

    fun cancelLivePreview(context: Context) {
        previewJob?.cancel()
        previewJob = null
        previewProgress.value = -1
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(PREVIEW_ISLAND_ID) }
    }

    fun playbackPayload(item: Playback?, playing: Boolean, position: Long, duration: Long): FocusPayload {
        val film = item?.film
        val title = film?.name?.takeIf { it.isNotBlank() } ?: "流光影院"
        val episode = item?.episode?.name.orEmpty()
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
            casting -> if (pct >= 0) "投屏 $pct%" else if (playing) "投屏中" else "投屏暂停"
            item.live -> if (playing) "直播中" else "直播暂停"
            pct >= 0 -> if (playing) "播放 $pct%" else "暂停 $pct%"
            else -> if (playing) "播放中" else "已暂停"
        }
        val content = buildList {
            if (episode.isNotBlank() && episode != title) add(episode)
            add(state)
            if (pct >= 0) add("$pct%")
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

    fun linkPayload(connected: Boolean, status: String): FocusPayload {
        val safe = CinemaShare.sanitizeText(status, 120).ifBlank { if (connected) "已连接电脑" else "等待连接电脑" }
        return FocusPayload(
            id = "site_link",
            channel = NotificationChannels.LIVE_ISLAND,
            title = "站点解析深度联动",
            content = safe,
            state = if (connected) "已连接" else "连接中",
            progress = -1,
            smallText = if (connected) "电脑已联动" else "联动连接中",
            shareTitle = "流光影院",
            shareContent = "电脑与手机站点联动",
            shareText = "流光影院 · 电脑与手机站点联动",
            indeterminate = !connected
        )
    }

    fun downloadPayload(title: String, done: Long, total: Long, paused: Boolean = false): FocusPayload {
        val safe = CinemaShare.sanitizeText(title, 100).ifBlank { "离线下载" }
        val state = if (paused) "已暂停" else if (total > 0 && done >= total) "已完成" else "正在下载"
        val pct = if (total > 0) ((done.coerceIn(0L, total).toDouble() / total) * 100.0).toInt().coerceIn(0, 100) else -1
        val pill = when {
            paused -> if (pct >= 0) "暂停 $pct%" else "下载暂停"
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
