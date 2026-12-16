package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.UserProblem
import org.json.JSONObject
import kotlin.math.roundToInt

/** ITGSA HE 1.0 sidecars. The timeline uses media time and never a wall-clock timer. */
internal data class HapticPoint(val time: Int,val amplitude: Float,val sharpness: Float)
internal data class HapticCue(val at: Long,val duration: Int,val points: List<HapticPoint>) {
    fun sample(t: Float): HapticPoint {
        val right = points.indexOfFirst { it.time >= t }
        if (right < 0) return points.last()
        if (right == 0) return points.first()
        val a = points[right-1]
        val b = points[right]
        val p = (t-a.time)/(b.time-a.time)
        return HapticPoint(t.roundToInt(),a.amplitude+p*(b.amplitude-a.amplitude),a.sharpness+p*(b.sharpness-a.sharpness))
    }
    fun length(speed: Float) = (duration / speed.coerceIn(.25f,3f)).roundToInt().coerceIn(18,1200)
}

internal class HapticScore private constructor(val cues: List<HapticCue>) {
    fun next(position: Long): Int {
        val result = cues.binarySearchBy(position.coerceAtLeast(0)) { it.at }
        return if (result >= 0) result else -result-1
    }
    companion object {
        const val MAX_BYTES = 1024*1024
        fun read(input: String): HapticScore {
            try {
                require(input.length <= MAX_BYTES)
                val json = JSONObject(input.removePrefix("\uFEFF"))
                require(json.getJSONObject("Metadata").getInt("Version") == 1)
                val rows = json.getJSONArray("Pattern")
                require(rows.length() in 1..4096)
                var end = 0L
                val cues = List(rows.length()) { index ->
                    val event = rows.getJSONObject(index).getJSONObject("Event")
                    val at = event.getLong("RelativeTime").also { require(it in end..86_400_000L) }
                    val parameters = event.getJSONObject("Parameters")
                    val level = parameters.getInt("Intensity").also { require(it in 0..100) } / 100f
                    val tone = parameters.getInt("Frequency").also { require(it in 0..100) } / 100f
                    when (event.getString("Type")) {
                        "transient" -> {
                            end = at + 1
                            HapticCue(at,0,listOf(HapticPoint(0,level,tone)))
                        }
                        "continuous" -> {
                            val duration = event.getInt("Duration").also { require(it in 1..5000) }
                            val curve = parameters.getJSONArray("Curve")
                            require(curve.length() in 2..64)
                            var previous = -1
                            val points = List(curve.length()) { p ->
                                val node = curve.getJSONObject(p)
                                val time = node.getInt("Time").also { require(it in previous+1..duration) }
                                previous = time
                                val amount = node.getDouble("Intensity").also { require(it in 0.0..1.0) }.toFloat()
                                val shift = node.getInt("Frequency").also { require(it in -100..100) } / 100f
                                if (p == 0) require(time == 0 && amount == 0f)
                                if (p == curve.length()-1) require(time == duration && amount == 0f)
                                HapticPoint(time,amount*level,(tone+shift).coerceIn(0f,1f))
                            }
                            end = at + duration
                            HapticCue(at,duration,points)
                        }
                        else -> throw IllegalArgumentException()
                    }
                }
                return HapticScore(cues)
            } catch (_: Exception) {
                throw UserProblem("无法读取震感轨道，请使用不重叠的 HE 1.0 事件")
            }
        }
    }
}
