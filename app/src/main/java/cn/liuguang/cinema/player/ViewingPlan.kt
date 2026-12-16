package cn.liuguang.cinema.player

import android.os.SystemClock
import androidx.compose.runtime.*
import cn.liuguang.cinema.data.*
import org.json.JSONObject
import kotlin.math.roundToLong

/** End credits may be anchored to the end, an absolute time, or a fraction of the episode. */
data class EpisodeTiming(val intro: Long = 0, val tail: Long = 0, val from: Long = 0,
                         val percentage: Double = 0.0, val own: Boolean = false) {
    fun start(duration: Long) = intro.takeIf { it in 1 until duration - 1000 } ?: 0L
    fun credits(duration: Long): Long {
        if (duration <= 0) return 0
        val mark = when {
            percentage > 0 && percentage < 100 -> (duration * percentage / 100.0).roundToLong()
            from > 0 -> from
            tail > 0 && tail < duration -> duration - tail
            else -> 0
        }
        return mark.takeIf { it in (start(duration) + 1000) until duration } ?: 0L
    }
    fun save(store: Vault, film: Film) = store.update("seriesTiming") { rows ->
        val key = film.identity
        if (!own) rows.remove(key)
        else {
            rows.put(key, JSONObject().put("intro",intro).put("tail",tail).put("from",from).put("percent",percentage))
            if (rows.length() > 400) rows.keys().asSequence().firstOrNull { it != key }?.let { rows.remove(it) }
        }
    }
    companion object {
        fun read(store: Vault, film: Film): EpisodeTiming {
            val raw = store.json("seriesTiming").optJSONObject(film.identity)
            fun seconds(key: String) = (store.string(key).toLongOrNull() ?: 0L).coerceIn(0,600)*1000
            return if (raw == null) EpisodeTiming(seconds("intro"),seconds("outro"))
            else EpisodeTiming(raw.optLong("intro"),raw.optLong("tail"),raw.optLong("from"),raw.optDouble("percent",0.0),true)
        }
    }
}

/** The monotonic clock and playback clock are intentionally independent. */
class ViewingPlan {
    var loopStart by mutableLongStateOf(-1L)
        private set
    var loopEnd by mutableLongStateOf(-1L)
        private set
    var remaining by mutableIntStateOf(0)
        private set
    var minutesLeft by mutableIntStateOf(0)
        private set
    var timing by mutableStateOf(EpisodeTiming())
        private set
    private var deadline = 0L
    private var key = ""
    private var album = ""
    private var checkedIntro = false
    private var checkedTail = false
    private var counted = false
    private var lastLoop = -1000L
    fun open(item: Playback, store: Vault, restoring: Boolean) {
        val collection = item.queue?.session ?: item.film.identity
        if (collection != album) cancelTimer()
        if (key != item.historyKey || !restoring) {
            resetLoop()
            checkedIntro = item.start > 0 || restoring
            checkedTail = false
            counted = false
        }
        key = item.historyKey
        album = collection
        timing = if (item.live || item.audio) EpisodeTiming() else EpisodeTiming.read(store,item.film)
    }
    fun apply(store: Vault, item: Playback, value: EpisodeTiming) {
        value.save(store,item.film)
        timing = EpisodeTiming.read(store,item.film)
        checkedIntro = true
        checkedTail = false
    }
    fun markA(at: Long) { loopStart = at.coerceAtLeast(0L); loopEnd = -1L }
    fun markB(at: Long): Boolean {
        if (loopStart < 0L || at < loopStart + 1000L) return false
        loopEnd = at
        return true
    }
    fun resetLoop() { loopStart = -1; loopEnd = -1; lastLoop = -1000 }
    fun cancelTimer() { deadline = 0L; minutesLeft = 0; remaining = 0 }
    fun stopIn(minutes: Int, now: Long = SystemClock.elapsedRealtime()) {
        cancelTimer()
        minutesLeft = minutes.coerceIn(1,240)
        deadline = now + minutesLeft*60000L
    }
    fun stopAfter(count: Int) { cancelTimer(); counted = false; remaining = count.coerceIn(1,30) }
    fun due(now: Long): Boolean {
        if (deadline == 0L) return false
        if (now >= deadline) { cancelTimer(); return true }
        minutesLeft = ((deadline-now+59999L)/60000L).toInt()
        return false
    }
    val sleepLabel get() = when {
        remaining > 0 -> "再播 $remaining 集"
        minutesLeft > 0 -> "剩余 $minutesLeft 分钟"
        else -> "未开启"
    }
    fun finishEpisode(): Boolean {
        if (remaining <= 0 || counted) return false
        counted = true
        remaining--
        return remaining == 0
    }
    fun introSeek(duration: Long): Long {
        if (checkedIntro || duration <= 0L) return 0
        checkedIntro = true
        return timing.start(duration)
    }
    fun reachedCredits(position: Long, duration: Long): Boolean {
        if (checkedTail || loopEnd > 0) return false
        val end = timing.credits(duration)
        if (end <= 0 || position < end) return false
        checkedTail = true
        return true
    }
    fun repeatAt(position: Long, now: Long): Long? {
        if (loopEnd <= loopStart || position < loopEnd || now - lastLoop < 500) return null
        lastLoop = now
        return loopStart
    }
}
