@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.os.Build
import android.media.MediaFormat
import android.media.MediaCrypto
import android.media.MediaCodecInfo.CodecCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.common.C
import androidx.media3.common.util.GlUtil
import androidx.media3.common.Format
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.common.ColorInfo

/** Media3 creates its effect sink only on first enable and keeps it beyond reset.
 * Decide on the playback thread with the complete adaptive group before codec init.
 * Passing an empty list on a direct route would still allocate a video graph. */
internal class PicturePipeline(private val options: PlaybackOptions, private val display: DisplayProfile) {
    @Volatile var route = PictureRoute.DIRECT
        private set
    private var selected = false
    val effect = ClarityEffect()
    private val restore = RestoreEffect()
    @Volatile private var rgb = false
    val conversion: String get() = when {
        route != PictureRoute.TONE_MAP -> ""
        !rgb -> "HDR → SDR · BT.709"
        !restore.drewFrame -> "正在准备色彩还原"
        restore.transfer == C.COLOR_TRANSFER_SDR -> "解码器已输出 SDR"
        else -> "HDR → SDR · BT.709 兼容模式"
    }

    // Query only for an eligible non-native stream on the playback thread.
    private fun useRgb() = Build.VERSION.SDK_INT < 29 ||
        !runCatching { GlUtil.isYuvTargetExtensionSupported() }.getOrDefault(false)

    fun renderer(builder: MediaCodecVideoRenderer.Builder): ForwardingRenderer {
        val codec = object : MediaCodecVideoRenderer(builder) {
            // The first format initializes the processing output. Subsequent decoded
            // input events carry the actual transfer into Media3's YUV sampler. Only
            // the RGB fallback owns that transfer and needs a plain SDR working space.
            // Neither the original codec input nor the public track metadata is retagged.
            private fun output(format: Format) =
                format.buildUpon().setColorInfo(ColorInfo.SDR_BT709_LIMITED).build()

            override fun maybeInitializeProcessingPipeline(format: Format): Boolean =
                super.maybeInitializeProcessingPipeline(if (route == PictureRoute.TONE_MAP) output(format) else format)
            override fun getMediaCodecConfiguration(codecInfo: MediaCodecInfo, format: Format,
                    crypto: MediaCrypto?, codecOperatingRate: Float): MediaCodecAdapter.Configuration {
                val configuration = super.getMediaCodecConfiguration(codecInfo,format,crypto,codecOperatingRate)
                if (rgb && codecInfo.softwareOnly) {
                    // Packed Y410/P010 cannot be sampled correctly by legacy 8-bit OES
                    // implementations. Ask the software decoder to dither down before
                    // the RGB transfer pass. The native HDR surface never uses this.
                    configuration.mediaFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        CodecCapabilities.COLOR_FormatYUV420Flexible)
                }
                return configuration
            }
            override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
                if (route == PictureRoute.CLARITY) effect.input(format)
                if (rgb) {
                    val decoded = mediaFormat?.takeIf { it.containsKey(MediaFormat.KEY_COLOR_TRANSFER) }
                        ?.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    restore.transfer = when (decoded) {
                        C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_HLG, C.COLOR_TRANSFER_ST2084 -> decoded
                        else -> format.colorInfo?.colorTransfer ?: 0
                    }
                }
                super.onOutputFormatChanged(if (rgb) output(format) else format,mediaFormat)
            }
        }
        if (Build.VERSION.SDK_INT <= 27) codec.setRenderTimeLimitMs(5)
        return object : ForwardingRenderer(codec) {
            override fun enable(configuration: RendererConfiguration, formats: Array<out Format>,
                                stream: SampleStream, positionUs: Long, joining: Boolean,
                                mayRenderStartOfStream: Boolean, startPositionUs: Long, offsetUs: Long,
                                mediaPeriodId: MediaSource.MediaPeriodId) {
                if (!selected) {
                    selected = true
                    if (!configuration.tunneling) {
                        route = formats.map { PicturePolicy.route(it,display,options,Build.VERSION.SDK_INT) }
                            .distinct().singleOrNull() ?: PictureRoute.DIRECT
                        when (route) {
                            PictureRoute.DIRECT -> Unit
                            PictureRoute.CLARITY -> codec.setVideoEffects(listOf(effect))
                            PictureRoute.TONE_MAP -> {
                                rgb = useRgb()
                                codec.setVideoEffects(if (rgb) listOf(restore) else emptyList())
                            }
                        }
                    }
                }
                super.enable(configuration,formats,stream,positionUs,joining,mayRenderStartOfStream,
                    startPositionUs,offsetUs,mediaPeriodId)
            }
        }
    }
}
