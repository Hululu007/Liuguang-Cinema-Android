package cn.liuguang.cinema.player

import android.os.SystemClock
import androidx.compose.runtime.*
import cn.liuguang.cinema.data.*
import org.json.JSONObject
import kotlin.math.roundToLong

/** Global defaults and work overrides have identical semantics. A disabled interval
 * keeps its values, including the optional opening scene and post-credits scene. */
data class EpisodeTiming(val intro: Long = 0, val tail: Long = 0, val from: Long = 0,
                         val percentage: Double = 0.0, val own: Boolean = false,
                         val introOn: Boolean = true, val outroOn: Boolean = true,
                         val opening: Long = 0L, val ending: Long = 0L,
                         val keepOpening: Boolean = false, val keepEnding: Boolean = false,
                         val enabled: Boolean = true) {
    fun start(duration: Long) = intro.takeIf {
        enabled && introOn && it in 1001 until duration - 1000 && (!keepOpening || opening < it)
    } ?: 0L
    fun credits(duration: Long): Long {
        if (!enabled || !outroOn || duration <= 0) return 0
        val mark = when {
            percentage > 0 && percentage < 100 -> (duration * percentage / 100.0).roundToLong()
            from > 0 -> from
            tail > 0 && tail < duration -> duration - tail
            else -> 0
        }
        return mark.takeIf { it in (start(duration) + 1000) until duration &&
            (!keepEnding || ending==0L || ending < duration-it) } ?: 0L
    }

    fun introTarget(position: Long, duration: Long): Long {
        val end = start(duration)
        if (end<=0L || position < (if (keepOpening) opening else 0L) || position>=end-750) return 0L
        return end
    }

    fun bonusStart(duration: Long): Long? =
        if (enabled && outroOn && keepEnding && ending in 1 until duration) duration-ending else null

    fun completed(position: Long, duration: Long): Boolean {
        if (position<=0 || duration<=0) return false
        if (bonusStart(duration)!=null) return position>=duration-1000
        val end = credits(duration)
        return position>=maxOf(duration-15000,(duration*.95).toLong()) ||
            end>0 && position>=maxOf(0,end-1000)
    }

    internal fun json() = JSONObject().put("intro",intro).put("tail",if (from>0 || percentage>0) 0L else tail)
        .put("from",if (percentage>0) 0L else from)
        .put("percent",percentage).put("introOn",introOn).put("outroOn",outroOn)
        .put("opening",opening).put("ending",ending)
        .put("keepOpening",keepOpening).put("keepEnding",keepEnding)

    fun save(store: Vault, film: Film) {
        store.put(MASTER,enabled)
        store.update("seriesTiming") { rows ->
            val key = keyFor(film)
            if (key!=film.identity) rows.remove(film.identity)
            if (!own) rows.remove(key)
            else {
                rows.put(key,json())
                if (rows.length() > 400) rows.keys().asSequence().firstOrNull { it != key }?.let { rows.remove(it) }
            }
        }
    }

    fun saveGlobal(store: Vault) {
        store.put(MASTER,enabled)
        store.put(DEFAULT,json())
    }

    companion object {
        const val MASTER = "playback.skipEnabled"
        const val DEFAULT = "timing.global"
        private const val MAX_MS = 21600000L
        internal fun keyFor(film: Film): String {
            val title = film.work.title
            return if (title.length<2 || title in setOf("正片","未知","视频","播放链接") ||
                film.site=="local" || film.site=="direct" || film.site.startsWith("server:")) film.identity
            else "show."+(title+"\u0000"+film.work.year).sha256()
        }
        fun read(store: Vault, film: Film): EpisodeTiming {
            val rows=store.json("seriesTiming")
            val raw = rows.optJSONObject(keyFor(film)) ?: rows.optJSONObject(film.identity)
            return if (raw == null) global(store) else fromJson(raw,true,store.flag(MASTER,true))
        }
        fun global(store: Vault) = fromJson(store.json(DEFAULT),false,store.flag(MASTER,true))

        internal fun migrate(previous:String,intro:String,outro:String):String {
            if (previous.isEmpty() && intro.isEmpty() && outro.isEmpty()) return ""
            val base=fromJson(JSONObject(previous.ifEmpty { "{}" }),false,true)
            fun ms(value:String,old:Long):Long {
                val seconds=value.toLongOrNull()?.coerceIn(0,21600) ?: return old
                return if (seconds==old/1000) old else seconds*1000
            }
            val tail=ms(outro,base.tail)
            return base.copy(intro=ms(intro,base.intro),tail=tail,
                from=if (tail>0) 0L else base.from,percentage=if (tail>0) 0.0 else base.percentage).json().toString()
        }
        internal fun fromJson(raw: JSONObject, own: Boolean, enabled: Boolean): EpisodeTiming {
            fun ms(key: String)=raw.optLong(key).coerceIn(0,86_400_000L)
            return EpisodeTiming(ms("intro"),ms("tail"),ms("from"),
                raw.optDouble("percent",0.0).takeIf { it>0.0 && it<100.0 } ?: 0.0,own,
                raw.optBoolean("introOn",true),raw.optBoolean("outroOn",true),
                ms("opening"),ms("ending"),raw.optBoolean("keepOpening"),raw.optBoolean("keepEnding"),enabled)
        }
        private val format=Regex("""[0-9]{1,5}(?::[0-9]{1,2}){0,2}(?:\.[0-9]{1,3})?""")
        internal fun parseTime(input: String): Long? {
            val text=input.trim().replace('：',':').replace(',','.')
            if (!format.matches(text)) return null
            val parts=text.split(':')
            if (parts.drop(1).any { it.toDouble()>=60 }) return null
            val seconds=parts.fold(0.0) { total,p -> total*60+p.toDouble() }
            return (seconds*1000).roundToLong().takeIf { it in 0..MAX_MS }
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
    private var initialPosition = 0L
    private var counted = false
    private var lastLoop = -1000L
    fun open(item: Playback, store: Vault, restoring: Boolean) {
        val collection = item.queue?.session ?: item.film.identity
        if (collection != album) cancelTimer()
        if (key != item.historyKey || !restoring) {
            resetLoop()
            initialPosition = item.start
            checkedIntro = false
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
        checkedIntro = false
        checkedTail = false
        initialPosition = 0L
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
    fun userSeek(position: Long, duration: Long) {
        // An explicit seek into a skipped section lets the viewer watch it once.
        if (position < timing.start(duration)) checkedIntro=true
        if (timing.credits(duration).let { it > 0 && position>=it }) checkedTail=true
    }
    fun introSeek(position: Long, duration: Long): Long {
        if (checkedIntro || duration<=0L || loopEnd>0) return 0
        val target=timing.introTarget(position,duration)
        if (target>0 || position>=timing.start(duration)-750) checkedIntro=true
        return target
    }
    fun reachedCredits(position: Long, duration: Long): Boolean {
        if (checkedTail || loopEnd > 0) return false
        val end = timing.credits(duration)
        if (end<=0) return false
        if (initialPosition>=end) { checkedTail=true; return false }
        if (position<end) return false
        checkedTail=true
        return true
    }
    fun repeatAt(position: Long, now: Long): Long? {
        if (loopEnd <= loopStart || position < loopEnd || now - lastLoop < 500) return null
        lastLoop = now
        return loopStart
    }
}
