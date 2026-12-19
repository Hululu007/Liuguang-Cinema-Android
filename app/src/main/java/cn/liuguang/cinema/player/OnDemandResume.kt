@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource

/** An episode ID can name a film one day and a rolling event the next.
 * Resolve the position from the first real playlist, before Media3 opens
 * any chunk. A later Player.Listener seek cannot cancel a completed 410. */
internal class OnDemandResume(source: MediaSource, private val positionMs: Long,
                              private val hls: HlsPlayback? = null) : WrappingMediaSource(source) {
    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        val window = if (newTimeline.windowCount == 1) newTimeline.getWindow(0,Timeline.Window()) else null
        val resume = selectPosition(hls?.initialPosition(positionMs) ?: positionMs,window?.durationUs ?: C.TIME_UNSET,
            window != null && !window.isPlaceholder && window.isSeekable,window?.isDynamic == true)
        if (resume == C.TIME_UNSET) {
            refreshSourceInfo(newTimeline)
            return
        }
        refreshSourceInfo(object : ForwardingTimeline(newTimeline) {
            override fun getWindow(windowIndex: Int, window: Timeline.Window, defaultPositionProjectionUs: Long): Timeline.Window {
                return super.getWindow(windowIndex,window,defaultPositionProjectionUs).apply {
                    defaultPositionUs = resume
                }
            }
        })
    }

    internal companion object {
        fun selectPosition(positionMs: Long, durationUs: Long, seekable: Boolean, dynamic: Boolean): Long {
            if (dynamic || !seekable || positionMs !in 1L..Long.MAX_VALUE/1000L) return C.TIME_UNSET
            val resume = positionMs*1000L
            return if (durationUs == C.TIME_UNSET || resume < durationUs) resume else C.TIME_UNSET
        }
    }
}
