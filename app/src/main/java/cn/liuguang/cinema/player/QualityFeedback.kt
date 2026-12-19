package cn.liuguang.cinema.player

import androidx.compose.runtime.*
import cn.liuguang.cinema.data.StreamChoice

/** Main-thread events from displayed frames, never an estimate, a tap or an
 * HTTP 200. There is no URL, user-provided error or playback credential in a cue. */
internal class QualityFeedback {
    class Notice(val label: String, val failure: Boolean, val at: Long)
    private data class Level(val height: Int, val width: Int, val bitrate: Int, val fps: Int, val choice: Int)
    var notice by mutableStateOf<Notice?>(null)
        private set
    var showing by mutableStateOf<StreamChoice?>(null)
        private set
    private var last: Level? = null
    val hasPicture get() = last != null
    private var failedAt = -1L
    private var changedAt = -1L
    private var pending = false
    private var restore = false

    fun begin(continuing: Boolean, replacing: Boolean, rollback: Boolean = false) {
        if (!continuing) {
            last = null
            showing = null
            failedAt = -1
            changedAt = -1
            notice = null
        }
        pending = replacing
        restore = rollback
    }
    fun clear(cue: Notice) { if (notice === cue) notice = null }
    fun failed(now: Long, automatic: Boolean, retained: Boolean) =
        warn(now,automatic,if (retained && hasPicture) "切换失败，保留原画质" else if (retained) "未能切换画质" else "切换失败，正在恢复")

    fun unavailable(now: Long, automatic: Boolean) = warn(now,automatic,"未能切换画质")

    private fun warn(now: Long, automatic: Boolean, message: String) {
        pending = false
        restore = false
        if (automatic && failedAt >= 0 && now-failedAt < 20_000) return
        failedAt = now
        notice = Notice((if (automatic) "自动" else "") + message,true,now)
    }

    fun rendered(now: Long, width: Int, height: Int, bitrate: Int, fps: Float,
                 choice: StreamChoice?, ordinal: Int, automatic: Boolean) {
        if (width <= 0 || height <= 0) return
        val rate = fps.takeIf { it.isFinite() && it > 0f }?.let { (it+.5f).toInt() } ?: 0
        val next = Level(height,width,bitrate,rate,ordinal)
        val prior = last
        last = next
        showing = choice
        val switched = pending
        pending = false
        if (restore) {
            restore = false
            notice = Notice("切换失败，已恢复原画质",true,now)
            return
        }
        if (prior == null) return
        val pixels = prior.height != height || prior.width != width
        val frames = prior.fps > 0 && rate > 0 && kotlin.math.abs(prior.fps-rate) > 2
        val bps = prior.bitrate > 0 && bitrate > 0 && kotlin.math.abs(prior.bitrate - bitrate) > prior.bitrate * .10
        if (!switched && !pixels && !frames && !bps && ordinal == prior.choice) return
        if (automatic && (changedAt >= 0 && now-changedAt < 1800 || failedAt >= 0 && now-failedAt < 1800)) return
        changedAt = now
        val tier = when {
            maxOf(width,height) >= 7680 -> "8K"
            minOf(width,height) >= 2160 || maxOf(width,height) >= 3840 -> "4K"
            minOf(width,height) >= 1440 || maxOf(width,height) >= 2560 -> "2K"
            else -> "${minOf(width,height)}P"
        }
        val detail = when {
            !pixels && bps -> " · " + ((bitrate/100_000L)/10.0) + " Mbps"
            rate >= 48 || frames -> " · $rate 帧"
            else -> ""
        }
        notice = Notice((if (automatic) "自动 · " else "") + tier + detail,false,now)
    }
}
