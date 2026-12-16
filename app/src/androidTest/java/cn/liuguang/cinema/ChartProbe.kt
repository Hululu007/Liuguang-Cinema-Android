package cn.liuguang.cinema

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.*
import kotlinx.coroutines.*

/** Only used by opt-in tests rendering generated colour bars. Check the
 * compositor and decoder separately. Never sample a user's own video. */
internal object ChartProbe {
    fun output(view: View): View? {
        if (view is SurfaceView || view is TextureView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) output(view.getChildAt(i))?.let { return it }
        return null
    }

    suspend fun colors(view: View): Int = withContext(Dispatchers.Main.immediate) {
        val frame = Bitmap.createBitmap(48,27,Bitmap.Config.ARGB_8888)
        val result = CompletableDeferred<Int>()
        val surface = if (view is SurfaceView) view.holder.surface
            else Surface(checkNotNull((view as TextureView).surfaceTexture))
        try {
            PixelCopy.request(surface,frame,{ result.complete(it) },Handler(Looper.getMainLooper()))
            val code = withTimeout(3500) { result.await() }
            if (code!=PixelCopy.SUCCESS) return@withContext -code
            val colors = mutableSetOf<Int>()
            for (y in 0 until frame.height) for (x in 0 until frame.width) colors.add(frame.getPixel(x,y) and 0xe0e0e0)
            colors.size
        } finally {
            if (view is TextureView) surface.release()
            if (result.isCompleted) frame.recycle()
        }
    }

    fun brightPixels(image: Bitmap, bounds: Rect): Int {
        val target = Rect(bounds)
        if (!target.intersect(0,0,image.width,image.height)) return -1
        var bright = 0
        for (y in 0 until 18) for (x in 0 until 32) {
            val c = image.getPixel(target.left + (2*x+1)*target.width()/64,target.top+(2*y+1)*target.height()/36)
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            if (maxOf(r,g,b)-minOf(r,g,b)>100) bright++
        }
        return bright
    }
}
