package cn.liuguang.cinema.data

/** This is a device preference, never a synced appearance or a forced orientation. */
enum class LayoutMode(val title: String, val detail: String) {
    Auto("自动","随当前窗口、系统电视模式和文字大小切换"),
    Tv("大屏电视","遥控器焦点、横向片单和全屏播控"),
    Tablet("平板","居中底栏、分栏浏览和左右换边"),
    Phone("常规手机","沉浸封面、底部导航和手势播放"),
    Small("小屏手机","紧凑片单、单手操作和精简播控");

    fun resolve(width: Float, height: Float, television: Boolean, fontScale: Float = 1f): LayoutMode {
        if (this != Auto) return this
        if (television) return Tv
        val short = minOf(width,height)
        val long = maxOf(width,height)
        // Use the window (including split-screen) and keep a handset in the same family on rotation.
        if (short >= 600f || width >= 840f && height >= 520f) return Tablet
        val typeAllowance = (fontScale - 1f).coerceIn(0f,.8f) * 90f
        return if (short < 360f + typeAllowance || long <= 640f) Small else Phone
    }

    companion object {
        fun read(value: String) = entries.firstOrNull { it.name == value } ?: Auto

        // Some Android boxes report NORMAL uiMode even while running Leanback.
        // A large window or a paired keyboard alone is not evidence of a TV.
        internal fun television(systemMode: Boolean, tvFeature: Boolean, noTouch: Boolean, dpad: Boolean) =
            systemMode || tvFeature || noTouch && dpad
    }
}
