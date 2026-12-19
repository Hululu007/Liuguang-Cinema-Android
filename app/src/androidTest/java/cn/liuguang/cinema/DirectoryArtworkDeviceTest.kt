package cn.liuguang.cinema

import android.graphics.Bitmap
import cn.liuguang.cinema.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class DirectoryArtworkDeviceTest {
    private val source = Site("https://catalog.example/repo","settings","菜单",3,"csp_ConfigCAT")

    private fun image(width: Int = 8): String {
        val bitmap = Bitmap.createBitmap(width,8,Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff317849.toInt())
            val payload = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,payload))
            "data:image/png;base64," + Base64.getEncoder().encodeToString(payload.toByteArray())
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun keepsInlineMenuImageOnlyOnLocalPage() {
        val inline = image()
        val row = JSONObject().put("vod_name","我的设置").put("action","options")
            .put("vod_pic",inline).put("vod_pic_slide",inline)
        val raw = JSONObject().put("list",org.json.JSONArray().put(row)).toString()
        fun menu(site: Site, linked: Boolean = false) =
            CatalogCodec.directory(raw,site,CatalogRequest("home"),linked).films.single()
        val item = menu(source)
        assertTrue(item.isCatalogAction)
        assertTrue(item.picture.isEmpty() && item.wide.isEmpty())
        assertArrayEquals(Base64.getDecoder().decode(inline.substringAfter(',')),item.directoryIcon!!.bytes)
        assertFalse("data:image" in item.wire(true).toString())
        assertFalse("data:image" in item.bookmark().toString())
        assertFalse("data:image" in item.toString())
        for (peer in listOf(menu(source.copy(fromPeer=true)),menu(source,true))) {
            assertNull(peer.directoryIcon)
            assertTrue(peer.picture.isEmpty() && peer.wide.isEmpty())
        }
    }

    @Test fun rejectsWrongTypeAndEnforcesPixelAndPageLimits() {
        val png = image()
        val prefix = "data:image/png;base64,"
        assertNull(DirectoryIcon.read(png.replace("png","jpeg")))
        assertNull(DirectoryIcon.read(png.replace("png","svg+xml")))
        assertNull(DirectoryIcon.read(prefix+Base64.getEncoder().encodeToString("<html/>".toByteArray())))
        assertNull(DirectoryIcon.read(prefix+"#not-base64#"))
        assertNull(DirectoryIcon.read(prefix+"A".repeat(512*1024)))
        assertNull(DirectoryIcon.read(image(width=4097)))
        val full = png.padEnd(512*1024,'\n')
        val rows = (1..5).map { Film(source.hash,it.toString(),"示例",wide=full) }
        val limited = DirectoryIcon.extract(CatalogPage(films=rows),local=true)
        assertEquals(4,limited.films.count { it.directoryIcon!=null })
        assertTrue(limited.films.all { it.wide.isEmpty() })
    }
}
