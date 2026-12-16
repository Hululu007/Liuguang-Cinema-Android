@file:androidx.annotation.OptIn(markerClass=[androidx.media3.common.util.UnstableApi::class])
package cn.liuguang.cinema

import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import cn.liuguang.cinema.player.PlaybackService

/** Monotonic ordering on cold starts. Do not log URLs and do not query pixels until after the pause. */
internal class OutputEvents(private val root: View) : Player.Listener, ViewTreeObserver.OnGlobalLayoutListener {
    private var seen: Player? = null
    private val begin = SystemClock.elapsedRealtime()
    private val events = mutableListOf<String>()
    private var previous = ""
    fun record(name:String) {
        val view = ChartProbe.output(root)
        val surface = (view as? SurfaceView)?.holder?.surface
        val state = "${view?.width}x${view?.height}/${System.identityHashCode(surface)}/${surface?.isValid}"
        if (name!="layout" || state!=previous) {
            if (events.size<30) events += "${SystemClock.elapsedRealtime()-begin}:$name($state)"
            previous=state
        }
        val player = PlaybackService.instance.value?.player
        if (player!=null && player!==seen) {
            seen?.removeListener(this)
            seen=player
            player.addListener(this)
        }
    }
    override fun onGlobalLayout() = record("layout")
    override fun onVideoSizeChanged(videoSize: VideoSize) = record("size")
    override fun onSurfaceSizeChanged(width:Int,height:Int) = record("surface$width")
    override fun onRenderedFirstFrame() = record("first")
    override fun onIsPlayingChanged(isPlaying:Boolean) = record("run$isPlaying")
    init { root.viewTreeObserver.addOnGlobalLayoutListener(this) }
    fun finish(): String {
        if(root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(this)
        seen?.removeListener(this)
        return events.joinToString(" ")
    }
}
