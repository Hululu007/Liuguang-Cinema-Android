@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/** One video-only GPU pass. No CPU bitmaps, readbacks or subtitle processing. */
internal abstract class PictureEffect(private val fragment: String) : GlEffect {
    @Volatile var drewFrame = false
        private set

    protected open fun configure(shader: GlProgram, width: Int, height: Int) = Unit
    protected open fun bind(shader: GlProgram) = Unit

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr) throw VideoFrameProcessingException("Unexpected HDR working space")
        return try { Program(context) } catch (e: Exception) { throw VideoFrameProcessingException(e) }
    }

    private inner class Program(context: Context) : BaseGlShaderProgram(false,1) {
        private val shader = GlProgram(context,"shaders/clarity.vert",fragment).apply {
            setBufferAttribute("aPosition",GlUtil.getNormalizedCoordinateBounds(),4)
        }
        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            this@PictureEffect.configure(shader,inputWidth,inputHeight)
            return Size(inputWidth,inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                shader.use()
                shader.setSamplerTexIdUniform("uVideo",inputTexId,0)
                bind(shader)
                shader.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4)
                GlUtil.checkGlError()
                if (!drewFrame) drewFrame = true
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e,presentationTimeUs)
            }
        }

        override fun release() {
            try {
                shader.delete()
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            } finally {
                super.release()
            }
        }
    }
}

/** Source rate is a hint about quantization, never a reason to raise gain
 * on a starved stream. Unknown bitrate uses the neutral profile. */
internal object ClarityTuning {
    fun gain(width: Int, height: Int, fps: Float, bitrate: Int): Float {
        if (!PicturePolicy.fits(width,height) || fps >= 48f || bitrate >= 35_000_000) return 0f
        val side = minOf(width,height)
        val strength = when {
            side <= 480 -> 1.22f
            side <= 720 -> 1.22f - .18f*(side-480)/240f
            else -> 1.04f - .22f*((side-720)/360f).coerceAtMost(1f)
        }
        if (bitrate <= 0 || !fps.isFinite() || fps < 1f) return strength * .92f
        val bpp = bitrate / (width.toFloat()*height*fps)
        val detail = ((bpp-.012f)/.065f).coerceIn(0f,1f)
        return strength * (.64f + .36f*detail*detail*(3f-2f*detail))
    }

    fun approach(current: Float, target: Float): Float =
        if (current < 0f || target <= 0f || kotlin.math.abs(target-current) < .004f) target
        else current + (target-current)*.32f
}

internal class ClarityEffect : PictureEffect("shaders/clarity.frag") {
    @Volatile private var target = -1f
    // Only the GL thread touches these two values.
    private var strength = -1f
    private var baseline = 0f

    fun input(format: androidx.media3.common.Format) {
        target = ClarityTuning.gain(format.width,format.height,format.frameRate,format.bitrate)
    }
    override fun configure(shader: GlProgram, width: Int, height: Int) {
        if (!PicturePolicy.fits(width,height)) throw VideoFrameProcessingException("Large frame")
        shader.setFloatsUniform("uPixel",floatArrayOf(1f/width,1f/height))
        baseline = ClarityTuning.gain(width,height,-1f,-1)
        if (strength < 0f) strength = target.takeIf { it >= 0f } ?: baseline
        shader.setFloatUniform("uStrength",strength)
    }
    override fun bind(shader: GlProgram) {
        val goal = target.takeIf { it >= 0f } ?: baseline
        if (strength == goal) return
        strength = ClarityTuning.approach(strength,goal)
        shader.setFloatUniform("uStrength",strength)
    }
}

/** For RGB external samplers without EXT_YUV_target. If the decoder already
 * emits SDR we must not process its output a second time. */
internal class RestoreEffect : PictureEffect("shaders/restore.frag") {
    @Volatile var transfer = 0
    override fun bind(shader: GlProgram) = shader.setIntUniform("uTransfer",transfer)
}
