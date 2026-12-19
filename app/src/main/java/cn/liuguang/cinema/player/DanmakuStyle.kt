package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Vault
import kotlin.math.roundToInt

/** Stored separately from account credentials, matching and block lists. Offsets follow
 * the desktop convention: a positive value brings a comment forward on the media clock. */
internal data class DanmakuStyle(
    val size: Float = 22f, val opacity: Float = .85f, val speed: Float = 1f, val coverage: Float = .5f,
    val density: Int = 1, val color: Int = 0, val outline: Boolean = true, val bold: Boolean = true,
    val scroll: Boolean = true, val top: Boolean = true, val bottom: Boolean = true,
    val colorful: Boolean = true, val advanceMs: Int = 0,
    val reverse: Boolean = true, val special: Boolean = true,
    val shadow: Boolean = true, val stroke: Float = 1f, val spacing: Float = 1f,
    val custom: Int = 0xffffff
) {
    val alpha get() = (opacity * 255f).roundToInt().coerceIn(0,255)
    val area get() = (coverage * 100f).roundToInt()
    fun accepts(cue: TimedText.Cue) = (colorful || (cue.color and 0xffffff) == 0xffffff) && when (cue.mode) {
        TimedText.Cue.TOP -> top
        TimedText.Cue.BOTTOM -> bottom
        TimedText.Cue.REVERSE -> scroll && reverse
        TimedText.Cue.SPECIAL -> special && cue.motion!=null
        else -> scroll
    }

    fun tint(rgb: Int) = when(color) {
        1 -> 0xffffffff.toInt()
        2 -> 0xffffd18a.toInt()
        3 -> 0xffa7b8ff.toInt()
        4 -> custom or -0x1000000
        else -> rgb
    }

    fun stamp(position: Long) = position + advanceMs

    private fun values() = mapOf(
            "dm.size" to size, "dm.opacity" to opacity, "dm.speed" to speed, "dm.coverage" to coverage,
            "dm.density" to density, "dm.color" to color, "dm.outline" to outline, "dm.bold" to bold,
            "dm.scroll" to scroll, "dm.top" to top, "dm.bottom" to bottom, "dm.colorful" to colorful,
            "dm.advanceMs" to advanceMs, "dm.reverse" to reverse, "dm.special" to special,
            "dm.shadow" to shadow, "dm.stroke" to stroke, "dm.spacing" to spacing, "dm.tint" to custom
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
    fun layoutKey() = copy(opacity=.85f,color=0,outline=true,advanceMs=0,shadow=true,stroke=1f,custom=0xffffff)

    companion object {
        val speeds = .5f..2f
        val areas = 10..100
        val strokes = .35f..2.5f
        val spacings = .9f..1.8f
        fun opacity(percent: Int) = (percent.coerceIn(20,100)*255f/100f).roundToInt()
        fun read(store: Vault) = read { store.string(it) }
        internal fun read(value: (String)->String): DanmakuStyle {
            fun int(key: String, low: Int, high: Int, fallback: Int) =
                value(key).toIntOrNull()?.takeIf { it in low..high } ?: fallback
            fun on(key: String) = value("dm."+key)!="false"
            return DanmakuStyle(cn.liuguang.cinema.data.TextSizes.comment(value("dm.size").ifBlank { value("danmakuSize") }),
                value("dm.opacity").toFloatOrNull()?.takeIf { it in .15f..1f }
                    ?: value("danmakuAlpha").toIntOrNull()?.takeIf { it in 51..255 }?.div(255f) ?: .85f,
                value("dm.speed").toFloatOrNull()?.takeIf { it in speeds } ?: 1f,
                value("dm.coverage").toFloatOrNull()?.takeIf { it in .1f..1f }
                    ?: value("dm.area").toIntOrNull()?.takeIf { it in areas }?.div(100f) ?: .5f,
                int("dm.density",0,3,1),int("dm.color",0,4,0),on("outline"),on("bold"),
                on("scroll"),on("top"),on("bottom"),on("colorful"),
                int("dm.advanceMs",-15000,15000,int("dm.advance",-15000,15000,0)),on("reverse"),on("special"),on("shadow"),
                value("dm.stroke").toFloatOrNull()?.takeIf { it in strokes } ?: 1f,
                value("dm.spacing").toFloatOrNull()?.takeIf { it in spacings } ?: 1f,
                int("dm.tint",0,0xffffff,0xffffff))
        }
    }
}
