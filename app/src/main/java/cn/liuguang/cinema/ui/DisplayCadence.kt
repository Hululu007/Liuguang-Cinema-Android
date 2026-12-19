package cn.liuguang.cinema.ui

import android.os.Build
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.preferredFrameRate
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.MainActivity

internal val LocalInteractiveFrames = staticCompositionLocalOf { false }

@OptIn(ExperimentalComposeUiApi::class)
@Composable internal fun Modifier.interactiveFrames(enabled: Boolean = LocalInteractiveFrames.current): Modifier =
    if (enabled && Build.VERSION.SDK_INT >= 35) preferredFrameRate(FrameRateCategory.High) else this

/** Hints only, never a display-mode switch or a synthetic frame generator. */
internal fun fastDisplayRate(rates: List<Float>, adaptive: Boolean, previous: Float, explicitMode: Int): Float? =
    if (adaptive || previous != 0f || explicitMode != 0) null else
        rates.filter { it.isFinite() && it > 60.5f }.maxOrNull()

/** Use Compose's per-frame vote on adaptive panels. On other phones the window gets
 * a bounded, same-resolution vote while the UI draws, released on idle or pause.
 * Video owns its own surface cadence; never override an existing app/window choice. */
@Composable internal fun rememberInteractiveFrames(enabled: Boolean, player: Boolean): Boolean {
    val activity = LocalActivity.current as? MainActivity ?: return false
    val available = enabled && !activity.inPip && !activity.multiWindow
    val vote = available && !player
    val orientation = LocalConfiguration.current.orientation
    LifecycleResumeEffect(vote,orientation) {
        val window = activity.window
        val view = window.decorView
        val display = view.display
        val params = window.attributes
        val rate = if (vote && display != null) {
            val current = display.mode
            val rates = display.supportedModes.filter {
                it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
            }.map { it.refreshRate }
            fastDisplayRate(rates,Build.VERSION.SDK_INT >= 36 && display.hasArrSupport(),
                params.preferredRefreshRate,params.preferredDisplayModeId)
        } else null
        val observer = view.viewTreeObserver
        val hints = if (rate != null && observer.isAlive) object : ViewTreeObserver.OnDrawListener,Runnable {
            var lastDraw = 0L
            var applied = false
            var scheduled = false
            var active = true
            // Submit the window preference before the first input frame. Draw
            // callbacks alone miss the tap and the first part of the transition.
            fun begin() {
                if (!active || !view.isAttachedToWindow) return
                lastDraw = SystemClock.uptimeMillis()
                if (!scheduled) run()
            }
            override fun onDraw() {
                if (!active) return
                lastDraw = SystemClock.uptimeMillis()
                if (!scheduled) scheduled = view.post(this)
            }
            override fun run() {
                if (!active || !view.isAttachedToWindow) { scheduled = false; return }
                val remaining = 900L - (SystemClock.uptimeMillis() - lastDraw)
                if (remaining <= 0L) {
                    release()
                    scheduled = false
                    return
                }
                val attrs = window.attributes
                if (!applied && attrs.preferredDisplayModeId == 0 && attrs.preferredRefreshRate == 0f) {
                    attrs.preferredRefreshRate = rate
                    window.attributes = attrs
                    applied = true
                }
                scheduled = view.postDelayed(this,remaining)
            }
            fun release() {
                if (!applied) return
                applied = false
                val attrs = window.attributes
                if (attrs.preferredRefreshRate == rate) {
                    attrs.preferredRefreshRate = 0f
                    window.attributes = attrs
                }
            }
        } else null
        val start = hints?.let { it::begin }
        if (hints != null) {
            observer.addOnDrawListener(hints)
            activity.onInteractionStart = start
        }
        onPauseOrDispose {
            if (hints != null) {
                if (activity.onInteractionStart === start) activity.onInteractionStart = null
                hints.active = false
                if (observer.isAlive) observer.removeOnDrawListener(hints)
                view.removeCallbacks(hints)
                hints.release()
            }
        }
    }
    return available
}

/** A direct HLS media playlist often omits FRAME-RATE. Count decoder output
 * timestamps (including frames skipped to follow a slow panel), never UI fps. */
internal class VideoCadence {
    private var lastMs = -1L
    private var lastCount = 0
    private var high = false

    fun needsFastMode(declared: Float,speed: Float,positionMs: Long,frames: Int): Boolean {
        val scale = if (speed.isFinite()) speed.coerceIn(.25f,3f) else 1f
        if (declared.isFinite() && declared in 1f..480f) return declared*scale > 61f
        val delta = positionMs-lastMs
        if (lastMs >= 0 && delta in 320..3600 && frames >= lastCount) {
            val rate = (frames-lastCount)*1000f/delta
            if (rate in 10f..480f) {
                if (rate*scale >= 72f) high=true
                if (rate*scale < 64f) high=false
            }
        }
        if (lastMs == -1L || delta >= 320L || delta < 0L || frames < lastCount) {
            lastMs=positionMs
            lastCount=frames
        }
        return high
    }
}

/** Same-resolution window preference, active only during high-fps video.
 * This complements the decoder surface vote when the stream lacks a declared rate. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable internal fun VideoFramePreference(activity: MainActivity, engine: cn.liuguang.cinema.player.PlaybackService,
                                                enabled: Boolean) {
    val exo = engine.exo
    val playing = enabled && engine.playing && exo != null && !activity.multiWindow
    val format = engine.inputFormat
    val orientation = LocalConfiguration.current.orientation
    LifecycleResumeEffect(playing,format,exo,orientation) {
        val window = activity.window
        val view = window.decorView
        val display = view.display
        val mode = display?.mode
        val options = if (playing && display != null && mode != null &&
            !activity.getSystemService(android.os.PowerManager::class.java).isPowerSaveMode) {
            display.supportedModes.filter {
                it.physicalWidth==mode.physicalWidth && it.physicalHeight==mode.physicalHeight
            }.map { it.refreshRate }
        } else emptyList()
        val rate = fastDisplayRate(options,false,window.attributes.preferredRefreshRate,window.attributes.preferredDisplayModeId)
        val task = if (rate != null && exo != null) object : Runnable {
            private val cadence = VideoCadence()
            private var owns = false
            override fun run() {
                if (!view.isAttachedToWindow || engine.exo !== exo || !exo.isPlaying) { release(); return }
                val counts = exo.videoDecoderCounters
                val total = if (counts == null) 0 else counts.renderedOutputBufferCount + counts.skippedOutputBufferCount +
                    counts.droppedBufferCount
                val high = cadence.needsFastMode(exo.videoFormat?.frameRate ?: -1f,exo.playbackParameters.speed,
                    exo.currentPosition,total)
                if (high && !owns) {
                    val attrs = window.attributes
                    if (attrs.preferredRefreshRate == 0f && attrs.preferredDisplayModeId == 0) {
                        attrs.preferredRefreshRate=rate
                        window.attributes=attrs
                        owns=true
                    }
                } else if (!high) release()
                view.postDelayed(this,if (high) 1100 else 430)
            }
            fun release() {
                if (!owns) return
                owns=false
                val attrs = window.attributes
                if (attrs.preferredRefreshRate==rate) {
                    attrs.preferredRefreshRate=0f
                    window.attributes=attrs
                }
            }
        } else null
        if (task != null) view.post(task)
        onPauseOrDispose {
            if (task != null) { view.removeCallbacks(task); task.release() }
        }
    }
}
