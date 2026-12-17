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

internal class ClarityEffect : PictureEffect("shaders/clarity.frag") {
    override fun configure(shader: GlProgram, width: Int, height: Int) {
        if (!PicturePolicy.fits(width,height)) throw VideoFrameProcessingException("Large frame")
        shader.setFloatsUniform("uPixel",floatArrayOf(1f/width,1f/height))
        shader.setFloatUniform("uStrength",when {
            minOf(width,height) < 576 -> 1.10f
            minOf(width,height) <= 720 -> .94f
            else -> .72f
        })
    }
}

/** For RGB external samplers without EXT_YUV_target. If the decoder already
 * emits SDR we must not process its output a second time. */
internal class RestoreEffect : PictureEffect("shaders/restore.frag") {
    @Volatile var transfer = 0
    override fun bind(shader: GlProgram) = shader.setIntUniform("uTransfer",transfer)
}
