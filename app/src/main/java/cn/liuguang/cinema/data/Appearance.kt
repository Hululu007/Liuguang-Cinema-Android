package cn.liuguang.cinema.data

/** Follow-system keeps each side independent. Unknown and cross-mode keys
 * fall back only on the affected side, including after an older backup. */
internal object Appearance {
    const val LIGHT = "theme.light"
    const val DARK = "theme.dark"
    val lightKeys = setOf("classicLight","summerLight")
    val darkKeys = setOf("classicDark","summerNight")
    val fixed = lightKeys + darkKeys

    fun light(key: String) = key.takeIf(lightKeys::contains) ?: "classicLight"
    fun dark(key: String) = key.takeIf(darkKeys::contains) ?: "classicDark"
    fun resolve(mode: String,lightKey: String,darkKey: String,night: Boolean) = when {
        mode in fixed -> mode
        night -> dark(darkKey)
        else -> light(lightKey)
    }
}

internal object TextSizes {
    val scale = .9f..1.25f
    val subtitles = 14f..30f
    val comments = 14f..36f
    fun read(raw: String,range: ClosedFloatingPointRange<Float>,fallback: Float) =
        raw.toFloatOrNull()?.takeIf { it.isFinite() && it in range } ?: fallback
    fun scale(raw: String) = read(raw,scale,1f)
    fun subtitle(raw: String) = read(raw,subtitles,19f)
    fun comment(raw: String) = read(raw,comments,22f)
    fun subtitle(raw: String,compact: Boolean,pip: Boolean): Float =
        subtitle(raw) * when {
            pip -> 11f/19f
            compact -> .86f
            else -> 1f
        }
}
