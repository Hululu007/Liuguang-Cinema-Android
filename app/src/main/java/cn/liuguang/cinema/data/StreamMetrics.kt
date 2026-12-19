package cn.liuguang.cinema.data

import org.json.JSONObject
import kotlin.math.roundToLong

/** Interpret only explicit, bounded video measurements. Missing data stays
 * unknown; the player must not adapt on dimensions guessed from a bare title. */
internal object StreamMetrics {
    private val dimensions = Regex("""(?i)(?<!\d)(\d{3,5})\s*[x×]\s*(\d{3,5})(?!\d)""")
    private val pixels = Regex("""(?i)(?<!\d)(\d{3,5})\s*p(?![a-z])""")
    private val ultra = Regex("""(?i)(?<!\d)([248])\s*k(?![a-z0-9])""")
    private val rate = Regex("""(?i)(\d{1,10}(?:\.\d{1,6})?)\s*(?:([kmg]?)(b)(?:ps|/s|it/s|its/s))?""")
    private val frames = Regex("""(?i)(\d{1,9}(?:\.\d{1,6})?)(?:\s*/\s*(\d{1,9}))?\s*(?:fps|帧)?""")

    fun labelHeight(label: String): Int {
        val value = label.take(96)
        dimensions.find(value)?.destructured?.let { (w,h) ->
            if (w.toInt() in 120..16384 && h.toInt() in 120..16384) return h.toInt()
        }
        pixels.find(value)?.groupValues?.get(1)?.toInt()?.takeIf { it in 120..16384 }?.let { return it }
        return when (ultra.find(value)?.groupValues?.get(1)) {
            "8" -> 4320
            "4" -> 2160
            "2" -> 1440
            else -> 0
        }
    }

    private inline fun <T:Any> value(row: JSONObject, keys: List<String>, convert: (String)->T?): T? {
        for (key in keys) {
            val raw = row.opt(key)
            if (raw !is String && raw !is Number) continue
            val text = raw.toString().trim()
            if (text.length in 1..64) convert(text)?.let { return it }
        }
        return null
    }

    private val sizes = listOf("height","video_height","videoHeight","resolution","dimensions")
    private val speeds = listOf("bandwidth","bitrate","bit_rate","bitRate","bps","average_bandwidth","averageBandwidth")
    private val frequencies = listOf("fps","frame_rate","frameRate","framerate","avg_frame_rate")

    fun height(row: JSONObject): Int = value(row,sizes) {
        it.toIntOrNull()?.takeIf { n -> n in 120..16384 } ?: labelHeight(it).takeIf { n -> n > 0 }
    } ?: 0

    fun bps(row: JSONObject): Long = value(row,speeds) { text ->
        val (number, prefix, unit) = rate.matchEntire(text)?.destructured ?: return@value null
        val factor = when (prefix.lowercase()) {
            "g" -> 1_000_000_000L
            "m" -> 1_000_000L
            "k" -> 1_000L
            else -> 1L
        }
        val bytes = unit == "B" && text.endsWith("B/s")
        (number.toDouble() * factor * (if (bytes) 8 else 1)).roundToLong()
            .takeIf { it in 16_000L..1_000_000_000L }
    } ?: 0L

    fun fps(row: JSONObject): Float = value(row,frequencies) { text ->
        val (number, divisor) = frames.matchEntire(text)?.destructured ?: return@value null
        val denominator = if (divisor.isEmpty()) 1 else divisor.toInt()
        if (denominator == 0) return@value null
        (number.toDouble() / denominator).toFloat().takeIf { it in 1f..480f }
    } ?: 0f
}
