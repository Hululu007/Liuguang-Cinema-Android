package cn.liuguang.cinema.player

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** In-memory only. Never store media IDs, titles, exception text, server names or absolute times. */
internal object PlaybackHealth {
    private class Sample(val exo: Boolean,val live: Boolean,val audio: Boolean,val retry: Boolean,
                         val started: Long = SystemClock.elapsedRealtime()) {
        var ready = -1L
        var video = -1L
        var buffering = 0
        var waits = 0L
        var since = -1L
        var dropped = 0
        var underruns = 0
        var error = 0
        fun finishWait() {
            if (since >= 0) { waits += SystemClock.elapsedRealtime() - since; since = -1L }
        }
        fun json() = JSONObject().put("player",if (exo) "EXO" else "IJK")
            .put("live",live).put("audioOnly",audio).put("automaticRetry",retry)
            .put("readyMs",ready).put("firstVideoFrameMs",if (exo) video else JSONObject.NULL)
            .put("bufferEventsAfterReady",buffering).put("completedBufferMs",waits)
            .put("droppedFrames",if (exo) dropped else JSONObject.NULL)
            .put("audioUnderruns",if (exo) underruns else JSONObject.NULL)
            .put("lastErrorCode",error)
    }
    private val samples = ArrayDeque<Sample>()
    private var active: Sample? = null
    @Synchronized fun open(exo: Boolean,live: Boolean,audio: Boolean,retry: Boolean,privateMode: Boolean) {
        end()
        if (privateMode) return
        if (samples.size >= 12) samples.removeFirst()
        active = Sample(exo,live,audio,retry).also(samples::addLast)
    }
    @Synchronized fun buffering() {
        active?.let { if (it.ready >= 0 && it.since < 0) { it.since = SystemClock.elapsedRealtime(); it.buffering++ } }
    }
    @Synchronized fun ready() {
        active?.let { if (it.ready < 0) it.ready = SystemClock.elapsedRealtime()-it.started; it.finishWait() }
    }
    @Synchronized fun rendered() { active?.let { if (it.video < 0) it.video = SystemClock.elapsedRealtime()-it.started } }
    @Synchronized fun dropped(count: Int) { active?.let { it.dropped += count } }
    @Synchronized fun underrun() { active?.let { it.underruns++ } }
    @Synchronized fun error(code: Int) { active?.error = code; end() }
    @Synchronized fun end() { active?.finishWait(); active = null }
    @Synchronized fun clear() { active = null; samples.clear() }
    @Synchronized fun json() = JSONArray(samples.map { it.json() })
}
