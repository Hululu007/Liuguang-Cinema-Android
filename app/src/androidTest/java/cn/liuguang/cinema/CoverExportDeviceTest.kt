package cn.liuguang.cinema

import android.content.Intent
import android.graphics.Bitmap
import android.provider.OpenableColumns
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.platform.ShareExport
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CoverExportDeviceTest {
    @Test fun originalJpegBytesReadGrantAndSelectableText() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val temp=File.createTempFile("cover-fixture-",".jpg",app.cacheDir)
        var created: File? = null
        val dir=File(app.cacheDir,"shared-art")
        try {
            val pixels=Bitmap.createBitmap(16,12,Bitmap.Config.ARGB_8888)
            temp.outputStream().use { assertTrue(pixels.compress(Bitmap.CompressFormat.JPEG,93,it)) }
            pixels.recycle()
            val bytes=temp.readBytes()
            val cover=ShareExport.stage(app,bytes)
            created=File(dir,requireNotNull(cover.uri.lastPathSegment))
            assertEquals(app.packageName+".covers",cover.uri.authority)
            assertEquals("image/jpeg",app.contentResolver.getType(cover.uri))
            app.contentResolver.query(cover.uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals("封面.jpg",it.getString(0))
            }
            app.contentResolver.openInputStream(cover.uri)!!.use { assertArrayEquals(bytes,it.readBytes()) }
            for (text in listOf("","公开片名\nhttps://example.org/watch?id=7")) {
                val request=ShareExport.intent(text,cover)
                assertEquals(Intent.ACTION_SEND,request.action)
                assertEquals(cover.uri,request.clipData!!.getItemAt(0).uri)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,request.flags)
                assertEquals(text.ifBlank { null },request.getStringExtra(Intent.EXTRA_TEXT))
                assertEquals("image/jpeg",request.type)
            }
            val text=ShareExport.intent("公开片名",null)
            assertEquals("text/plain",text.type)
            assertNull(text.clipData)
            assertFalse(text.hasExtra(Intent.EXTRA_STREAM))
            assertTrue(runCatching { ShareExport.stage(app,"<html>".toByteArray()) }.isFailure)
        } finally {
            temp.delete()
            created?.takeIf { it.parentFile==dir && it.name.startsWith("cover-") }?.delete()
        }
    }
}
