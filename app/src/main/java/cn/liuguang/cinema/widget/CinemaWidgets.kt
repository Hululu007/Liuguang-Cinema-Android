package cn.liuguang.cinema.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Resume
import cn.liuguang.cinema.data.text
import cn.liuguang.cinema.link.LinkService
import cn.liuguang.cinema.player.PlaybackService
import org.json.JSONArray
import org.json.JSONObject

data class ContinueSnapshot(
    val title: String,
    val episode: String,
    val position: Long,
    val duration: Long,
    val percent: Int,
    val playing: Boolean,
    val hasHistory: Boolean,
    val statusText: String
)

data class HubSnapshot(
    val connected: Boolean,
    val status: String,
    val shortStatus: String
)

/** Pure snapshot/progress logic shared by the widget providers and JVM regressions. */
object WidgetSnapshot {
    fun progressPercent(position: Long, duration: Long): Int {
        if (duration <= 0L) return 0
        return ((position.coerceIn(0L, duration).toDouble() / duration) * 100.0)
            .toInt().coerceIn(0, 100)
    }

    fun formatClock(seconds: Long): String {
        val total = seconds.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    fun emptyContinue(): ContinueSnapshot = ContinueSnapshot(
        title = "", episode = "", position = 0, duration = 0, percent = 0,
        playing = false, hasHistory = false, statusText = "还没有观看记录"
    )

    fun continueState(
        history: JSONArray,
        progress: JSONObject,
        liveTitle: String? = null,
        liveEpisode: String? = null,
        livePosition: Long? = null,
        liveDuration: Long? = null,
        playing: Boolean = false,
        privateMode: Boolean = false
    ): ContinueSnapshot {
        if (privateMode || history.length() == 0) return emptyContinue()
        val row = history.optJSONObject(0) ?: return emptyContinue()
        val title = row.text("vod_name").ifBlank { row.text("name") }.ifBlank { "未命名影片" }
        val identity = row.text("identity")
        val resume = progress.optJSONObject(identity)?.let(Resume::read) ?: Resume()
        val samePlaying = playing && liveTitle != null && liveTitle == title
        val position = if (samePlaying && livePosition != null) livePosition else resume.position
        val duration = if (samePlaying && liveDuration != null) liveDuration else resume.duration
        val episode = when {
            samePlaying && !liveEpisode.isNullOrBlank() -> liveEpisode
            resume.episode.isNotBlank() -> resume.episode
            else -> ""
        }
        val percent = progressPercent(position, duration)
        val seconds = (position.coerceAtLeast(0L)) / 1000L
        val status = when {
            samePlaying -> "正在播放 · $percent%"
            duration > 0L -> "上次看到 ${formatClock(seconds)} · $percent%"
            position > 0L -> "上次看到 ${formatClock(seconds)}"
            else -> "点击继续观看"
        }
        return ContinueSnapshot(title, episode, position.coerceAtLeast(0), duration.coerceAtLeast(0),
            percent, samePlaying, true, status)
    }

    fun hubState(linkEnabled: Boolean, status: String, privateMode: Boolean = false): HubSnapshot {
        val clean = status.trim().ifBlank { "尚未连接电脑" }
        if (!linkEnabled) return HubSnapshot(false, "站点联动已关闭", "已关闭")
        val connected = clean.startsWith("已连接")
        val summary = if (connected) "已连接" else if (clean.contains("等待扫码")) "等待扫码" else "未连接"
        return HubSnapshot(connected, if (privateMode) "站点联动 · $summary" else clean, summary)
    }
}

object CinemaWidgets {
    private const val ACTION_CONTINUE = "widget_continue"
    private const val ACTION_OPEN = "widget_open"
    private const val TARGET_SEARCH = "search"
    private const val TARGET_HOME = "home"
    private const val TARGET_LIVE = "live"
    private const val TARGET_CHANNELS = "channels"
    private const val TARGET_LINK = "link"

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cinema-widgets").apply { isDaemon = true }
    }

    private data class LivePlaybackMark(
        val title: String?,
        val episode: String?,
        val position: Long?,
        val duration: Long,
        val playing: Boolean
    )

    private fun captureLivePlayback(): LivePlaybackMark {
        val service = PlaybackService.instance.value
        val item: Playback? = service?.current
        val playing = service?.playing == true && item != null && !item.live
        val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val position = if (main) runCatching { service?.player?.currentPosition }.getOrNull() else null
        val duration = if (main) runCatching { service?.player?.duration }.getOrNull() ?: 0L else 0L
        return LivePlaybackMark(
            title = if (playing) item?.film?.name else null,
            episode = item?.episode?.name,
            position = position,
            duration = duration,
            playing = playing
        )
    }

    fun updateAll(context: Context) {
        val app = context.applicationContext ?: context
        val live = captureLivePlayback()
        worker.execute {
            runCatching { updateContinueSync(app, live) }
            runCatching { updateHubSync(app) }
        }
    }

    internal fun updateContinueAsync(context: Context, finish: (() -> Unit)? = null) {
        val app = context.applicationContext ?: context
        val live = captureLivePlayback()
        worker.execute {
            try { runCatching { updateContinueSync(app, live) } }
            finally { finish?.invoke() }
        }
    }

    internal fun updateHubAsync(context: Context, finish: (() -> Unit)? = null) {
        val app = context.applicationContext ?: context
        worker.execute {
            try { runCatching { updateHubSync(app) } }
            finally { finish?.invoke() }
        }
    }

    private fun mainIntent(context: Context, action: String, requestCode: Int, target: String = ""): PendingIntent? {
        return runCatching {
            val intent = Intent(context, MainActivity::class.java).apply {
                this.action = action
                if (target.isNotBlank()) putExtra("widget_target", target)
                data = Uri.parse("liuguang://widget/$action/" + target.ifBlank { "default" } + "/$requestCode")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }.getOrNull()
    }

    fun continueSnapshot(context: Context): ContinueSnapshot = continueSnapshotWith(context, captureLivePlayback())

    private fun continueSnapshotWith(context: Context, live: LivePlaybackMark): ContinueSnapshot {
        if (!cn.liuguang.cinema.platform.LegalAccess.allowed(context)) return WidgetSnapshot.emptyContinue()
        val store = runCatching { CinemaData.localVault(context) }.getOrNull() ?: return WidgetSnapshot.emptyContinue()
        if (store.flag("private")) return WidgetSnapshot.emptyContinue()
        val history = runCatching { store.array("history") }.getOrNull() ?: return WidgetSnapshot.emptyContinue()
        val progress = runCatching { store.json("progress") }.getOrNull() ?: JSONObject()
        return WidgetSnapshot.continueState(
            history, progress,
            liveTitle = live.title,
            liveEpisode = live.episode,
            livePosition = live.position,
            liveDuration = live.duration,
            playing = live.playing,
            privateMode = false
        )
    }

    fun hubSnapshot(context: Context): HubSnapshot {
        if (!cn.liuguang.cinema.platform.LegalAccess.allowed(context)) return WidgetSnapshot.hubState(false,"")
        return runCatching {
            val store = CinemaData.localVault(context)
            WidgetSnapshot.hubState(store.flag("link.enabled"), LinkService.status.value, store.flag("private"))
        }.getOrElse { WidgetSnapshot.hubState(false,"") }
    }

    fun continueViews(context: Context, widgetId: Int, snapshot: ContinueSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_continue)
        views.setViewVisibility(R.id.widgetContinueContent, if (snapshot.hasHistory) android.view.View.VISIBLE else android.view.View.GONE)
        views.setViewVisibility(R.id.widgetEmpty, if (snapshot.hasHistory) android.view.View.GONE else android.view.View.VISIBLE)
        mainIntent(context, ACTION_CONTINUE, 7100 + widgetId)?.let { views.setOnClickPendingIntent(R.id.widgetContinueRoot, it) }
        if (snapshot.hasHistory) {
            views.setTextViewText(R.id.widgetContinueTitle, snapshot.title)
            views.setTextViewText(R.id.widgetContinueEpisode,
                snapshot.episode.ifBlank { "继续观看" })
            views.setTextViewText(R.id.widgetContinueStatus, snapshot.statusText)
            views.setProgressBar(R.id.widgetContinueProgress, 100, snapshot.percent, false)
            views.setTextViewText(R.id.widgetContinuePercent, "${snapshot.percent}%")
        } else {
            // RemoteViews.reapply can keep old values in a hidden subtree.
            views.setTextViewText(R.id.widgetContinueTitle, "")
            views.setTextViewText(R.id.widgetContinueEpisode, "")
            views.setTextViewText(R.id.widgetContinueStatus, "")
            views.setTextViewText(R.id.widgetContinuePercent, "")
            views.setProgressBar(R.id.widgetContinueProgress, 100, 0, false)
        }
        return views
    }

    fun updateContinue(context: Context) = updateContinueAsync(context)

    private fun updateContinueSync(context: Context, live: LivePlaybackMark) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(context, ContinueWatchingWidgetProvider::class.java))
        if (ids.isEmpty()) return
        val snapshot = continueSnapshotWith(context, live)
        for (id in ids) {
            val views = continueViews(context, id, snapshot)
            manager.updateAppWidget(id, views)
        }
    }

    fun hubViews(context: Context, widgetId: Int, snapshot: HubSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hub)
        views.setTextViewText(R.id.widgetHubStatus, snapshot.status)
        views.setTextViewText(R.id.widgetHubBadge, snapshot.shortStatus)
        views.setImageViewResource(R.id.widgetHubDot,
            if (snapshot.connected) R.drawable.widget_dot_live else R.drawable.widget_dot_idle)
        mainIntent(context, ACTION_OPEN, 7200 + widgetId, TARGET_LINK)?.let { views.setOnClickPendingIntent(R.id.widgetHubStatusRow, it) }
        mainIntent(context, ACTION_OPEN, 7210 + widgetId, TARGET_SEARCH)?.let { views.setOnClickPendingIntent(R.id.widgetHubSearch, it) }
        mainIntent(context, ACTION_OPEN, 7220 + widgetId, TARGET_HOME)?.let { views.setOnClickPendingIntent(R.id.widgetHubHome, it) }
        mainIntent(context, ACTION_OPEN, 7230 + widgetId, TARGET_LIVE)?.let { views.setOnClickPendingIntent(R.id.widgetHubLive, it) }
        mainIntent(context, ACTION_OPEN, 7240 + widgetId, TARGET_CHANNELS)?.let { views.setOnClickPendingIntent(R.id.widgetHubChannels, it) }
        return views
    }

    fun updateHub(context: Context) = updateHubAsync(context)

    private fun updateHubSync(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(context, CinemaHubWidgetProvider::class.java))
        if (ids.isEmpty()) return
        val snapshot = hubSnapshot(context)
        for (id in ids) {
            val views = hubViews(context, id, snapshot)
            manager.updateAppWidget(id, views)
        }
    }
}
