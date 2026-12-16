package cn.liuguang.cinema

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Resolve through PackageManager, including density and SDK resource selection. */
class LauncherDeviceTest {
    @Test fun launchersKeepSignalAndTitle() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = app.packageManager
        val name = app.packageName
        val banner = checkNotNull(pm.getApplicationBanner(name))
        val icon = pm.getApplicationIcon(name) as AdaptiveIconDrawable
        if (Build.VERSION.SDK_INT >= 33) assertNotNull(icon.monochrome)
        assertTrue(kotlin.math.abs(banner.intrinsicWidth * 9 - banner.intrinsicHeight * 16) <= 16)
        fun draw(label:String, drawable:Drawable, width:Int, height:Int, check:(Bitmap)->Unit) {
            val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
            try {
                drawable.setBounds(0,0,width,height)
                drawable.draw(Canvas(bitmap))
                if (InstrumentationRegistry.getArguments().getString("art") == "1" && BuildConfig.DEBUG) {
                    val dir = File(checkNotNull(app.getExternalFilesDir(null)),"branding").apply { mkdirs() }
                    File(dir,"$label.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
                }
                check(bitmap)
            } finally { bitmap.recycle() }
        }
        fun bright(pixel:Int) = Color.red(pixel)>185 && Color.green(pixel)>185 && Color.blue(pixel)>185
        fun signal(pixel:Int) = Color.red(pixel)>190 && Color.green(pixel)<150 && Color.blue(pixel)<155
        for (k in listOf(1,2)) draw("tv-$k",banner,320*k,180*k) { bitmap ->
            for (i in 0..3) {
                val left = (108 + i*42)*k
                val count = (left until left+38*k).sumOf { x -> (70*k until 111*k).count { bright(bitmap.getPixel(x,it)) } }
                assertTrue("Missing wordmark at $i",count > 120*k*k)
            }
            assertTrue((44*k until 92*k).any { signal(bitmap.getPixel(it,90*k)) })
        }
        draw("launcher",icon,216,216) { bitmap ->
            assertTrue(bright(bitmap.getPixel(108,108)))
            assertTrue((140..182).any { x -> (28..77).any { signal(bitmap.getPixel(x,it)) } })
        }
    }
}
