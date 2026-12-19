package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Vault
import kotlin.math.roundToInt

/** Stored separately from account credentials, matching and block lists. Offsets follow
 * the desktop convention: a positive value brings a comment forward on the media clock. */
internal data class DanmakuStyle(
    val size: Float = 22f, val alpha: Int = 217, val speed: Float = 1f, val area: Int = 50,
    val density: Int = 1, val color: Int = 0, val outline: Boolean = true, val bold: Boolean = true,
    val scroll: Boolean = true, val top: Boolean = true, val bottom: Boolean = true,
    val colorful: Boolean = true, val advanceMs: Int = 0
) {
    fun accepts(cue: TimedText.Cue) = (colorful || (cue.color and 0xffffff) == 0xffffff) && when (cue.mode) {
        TimedText.Cue.TOP -> top
        TimedText.Cue.BOTTOM -> bottom
        else -> scroll
    }

    fun tint(rgb: Int) = when(color) {
        1 -> 0xffffffff.toInt()
        2 -> 0xffffd18a.toInt()
        3 -> 0xffa7b8ff.toInt()
        else -> rgb
    }

    fun stamp(position: Long) = position + advanceMs

    private fun values() = mapOf(
            "danmakuSize" to size, "danmakuAlpha" to alpha, "dm.speed" to speed, "dm.area" to area,
            "dm.density" to density, "dm.color" to color, "dm.outline" to outline, "dm.bold" to bold,
            "dm.scroll" to scroll, "dm.top" to top, "dm.bottom" to bottom, "dm.colorful" to colorful,
            "dm.advance" to advanceMs
        )

    /** A gesture edits the fields changed from its own source snapshot. It must
     * never overwrite another control's newer values while recomposition catches up. */
    internal fun changesFrom(previous: DanmakuStyle): Map<String,Any> {
        val old = previous.values()
        return values().filter { (key,value) -> old[key] != value }
    }

    fun write(store: Vault, previous: DanmakuStyle = read(store)) {
        for ((key,value) in changesFrom(previous)) store.put(key,value)
    }

    /** Changing tint, opacity, outline or timing does not require measuring a new layout. */
    fun layoutKey() = copy(alpha=217,color=0,outline=true,advanceMs=0)

    companion object {
        val speeds = listOf(.6f,.8f,1f,1.25f,1.5f)
        val areas = listOf(25,50,75,100)
        fun opacity(percent: Int) = (percent.coerceIn(20,100)*255f/100f).roundToInt()
        fun read(store: Vault) = read { store.string(it) }
        internal fun read(value: (String)->String): DanmakuStyle {
            fun int(key: String, low: Int, high: Int, fallback: Int) =
                value(key).toIntOrNull()?.takeIf { it in low..high } ?: fallback
            fun on(key: String) = value("dm."+key)!="false"
            return DanmakuStyle(cn.liuguang.cinema.data.TextSizes.comment(value("danmakuSize")),
                int("danmakuAlpha",51,255,217),
                value("dm.speed").toFloatOrNull()?.takeIf { it in speeds } ?: 1f,
                value("dm.area").toIntOrNull()?.takeIf { it in areas } ?: 50,
                int("dm.density",0,3,1),int("dm.color",0,3,0),on("outline"),on("bold"),
                on("scroll"),on("top"),on("bottom"),on("colorful"),
                int("dm.advance",-15000,15000,0))
        }
    }
}
