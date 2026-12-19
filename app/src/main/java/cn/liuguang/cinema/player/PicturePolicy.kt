@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.os.Build
import android.view.Display
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes

/** Separate the input signal, display capabilities and actual processing route. */
internal enum class Signal(val title: String) { SDR("SDR"), PQ("HDR · PQ"), HLG("HDR · HLG"), DV("杜比视界"), UNKNOWN("未标注") }
internal enum class PictureRoute { DIRECT, CLARITY, TONE_MAP }

internal data class DisplayProfile(val dolby: Boolean, val pq: Boolean, val hlg: Boolean, val plus: Boolean) {
    val label get() = listOfNotNull("杜比视界".takeIf { dolby }, "HDR10".takeIf { pq },
        "HDR10+".takeIf { plus }, "HLG".takeIf { hlg }).joinToString(" · ").ifBlank { "未报告 HDR 能力" }

    companion object {
        @Suppress("DEPRECATION")
        fun read(display: Display?): DisplayProfile {
            val types = runCatching { display?.let {
                if (Build.VERSION.SDK_INT >= 34) it.mode.supportedHdrTypes else it.hdrCapabilities?.supportedHdrTypes
            } }.getOrNull() ?: intArrayOf()
            return DisplayProfile(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in types,
                Display.HdrCapabilities.HDR_TYPE_HDR10 in types, Display.HdrCapabilities.HDR_TYPE_HLG in types,
                Build.VERSION.SDK_INT >= 29 && Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS in types)
        }
    }
}

internal object PicturePolicy {
    private val dvCodec = Regex("""(?i)(?:^|,\s*)(?:dvhe|dvh1|dvav|dva1|dav1)(?:\.|$)""")
    fun signal(f: Format): Signal = when {
        f.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || dvCodec.containsMatchIn(f.codecs.orEmpty()) -> Signal.DV
        f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> Signal.PQ
        f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> Signal.HLG
        f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_SDR -> Signal.SDR
        else -> Signal.UNKNOWN
    }

    fun nativeSignal(f: Format) = when (signal(f)) {
        Signal.DV,Signal.HLG,Signal.PQ -> true
        else -> f.colorInfo?.colorSpace == C.COLOR_SPACE_BT2020 || f.colorInfo?.hdrStaticInfo != null
    }
    fun fits(width: Int, height: Int) = width > 0 && height > 0 &&
        maxOf(width,height) <= 1920 && minOf(width,height) <= 1080
    fun intensive(f: Format) = nativeSignal(f) || f.frameRate >= 48f ||
        f.width > 0 && f.height > 0 && !fits(f.width,f.height) || f.bitrate >= 35_000_000

    /** Only a PQ/HLG compatible base layer can be treated as HDR on non-DV hardware.
     * Dolby Vision profile 5 is not ordinary BT.2020 and must never be recolored as PQ. */
    private fun compatibleBase(f: Format): Boolean {
        val codec = f.codecs.orEmpty().substringBefore(',').lowercase().split('.')
        return codec.first() in setOf("dvhe","dvh1") && codec.getOrNull(1)?.toIntOrNull() in listOf(7,8)
    }

    fun route(f: Format, display: DisplayProfile, options: PlaybackOptions, api: Int): PictureRoute {
        if (f.drmInitData != null || f.cryptoType != C.CRYPTO_TYPE_NONE || options.engine != "exo" ||
            (options.tunnel && options.decoder != "soft")) return PictureRoute.DIRECT
        val signal = signal(f)
        if (nativeSignal(f)) {
            if (!options.restoreColor || api < 26 ||
                signal == Signal.DV && (display.dolby || !compatibleBase(f))) return PictureRoute.DIRECT
            val color = f.colorInfo ?: return PictureRoute.DIRECT
            if (!color.isDataSpaceValid || color.colorSpace != C.COLOR_SPACE_BT2020) return PictureRoute.DIRECT
            val needsSdr = when (color.colorTransfer) {
                C.COLOR_TRANSFER_ST2084 -> !display.pq && !display.plus
                C.COLOR_TRANSFER_HLG -> !display.hlg
                else -> false
            }
            return if (needsSdr) PictureRoute.TONE_MAP else PictureRoute.DIRECT
        }
        if (!options.clarity || intensive(f) || !fits(f.width,f.height)) return PictureRoute.DIRECT
        // Untagged HEVC / AV1 may acquire HDR metadata only after the codec has started.
        if (signal != Signal.SDR && f.sampleMimeType !in listOf(MimeTypes.VIDEO_H264,MimeTypes.VIDEO_MPEG2,
                MimeTypes.VIDEO_MP4V,MimeTypes.VIDEO_VP8)) return PictureRoute.DIRECT
        return PictureRoute.CLARITY
    }
}
