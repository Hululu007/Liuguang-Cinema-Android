package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.MediaDocument
import cn.liuguang.cinema.player.MediaDocumentFailure
import cn.liuguang.cinema.player.MediaDocumentFailure.Kind
import cn.liuguang.cinema.player.PreparedManifest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MediaDocumentTest {
    private val direct = "https://example.org/watch?key=value"
    private val target = "https://example.org/clip/main.m3u8"
    private val player = """<html><video controls><source src="/clip/main.m3u8"></video></html>"""
    private fun inspect(bytes: ByteArray,mime: String = "text/html",allowLink: Boolean = true,
                        rules: List<SniffRule> = emptyList(),root: String = direct,last: String = root,
                        code: Int = 200,range: String? = null): MediaDocument.Notice? {
        val request = Request.Builder().url(last).build()
        Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(code).message("OK")
            .apply { if (range != null) header("Content-Range",range) }
            .body(bytes.toResponseBody(mime.toMediaType())).build().use { response ->
                val notice = MediaDocument.inspect(response,response.peekBody(512).bytes(),root.toHttpUrl(),rules,allowLink)
                // Inspecting a response must leave the entire source stream readable.
                assertArrayEquals(bytes,response.body!!.bytes())
                return notice
            }
    }

    @Test fun documentsAndBinaryMediaWithTheSameOpaqueAddressStayDistinct() {
        assertFalse(direct.mediaUrl())
        assertEquals(target,inspect(player.toByteArray(),mime="application/octet-stream")?.target)
        for (value in listOf("#EXTM3U\n#EXTINF:4,\nclip.ts", "<?xml version=\"1.0\"?><MPD xmlns=\"demo\"></MPD>")) {
            assertNull(inspect(value.toByteArray()))
            assertNotNull(PreparedManifest.mime(value.toByteArray()))
        }
        for (bytes in listOf(byteArrayOf(0,0,0,20) + "ftypisom".toByteArray(),byteArrayOf(71,0,17,1),
            byteArrayOf(0x89.toByte(),80,78,71,13,10,26,10) + ByteArray(188),
            "GIF89a".toByteArray() + ByteArray(4096),"FLV\u0001".toByteArray(),
            "[unrelated".toByteArray(),byteArrayOf())) assertNull(inspect(bytes))
        // A declared media path returning an HTML error can still be identified,
        // but must not lead to another page-to-page recursion.
        val pseudo = inspect(player.toByteArray(),root="https://example.org/clip.mp4")
        assertEquals(Kind.PAGE,pseudo?.kind)
        assertNull(pseudo?.target)
    }

    @Test fun responseRecoveryFollowsOneExplicitPublicMediaElementAndNoPageText() {
        val allowed = listOf(SniffRule(hosts=listOf("example.org"),regex=listOf("/watch")))
        assertEquals(target,inspect(player.toByteArray(),rules=allowed)?.target)
        val relative = """<body><video src="next.mp4?a=1&amp;b=2"></video></body>""".toByteArray()
        assertEquals("https://cdn.example.org/route/next.mp4?a=1&b=2",
            inspect(relative,last="https://cdn.example.org/route/page")?.target)
        assertNull(inspect(player.toByteArray(),rules=listOf(SniffRule(hosts=listOf("other.example"))))?.target)
        assertNull(inspect(player.toByteArray(),rules=listOf(SniffRule(exclude=listOf("/clip"))))?.target)
        assertNull(inspect(player.toByteArray(),code=206)?.target)
        val bytes = player.toByteArray()
        assertNull(inspect(bytes,code=206,range="bytes 0-${bytes.lastIndex}/99999")?.target)
        assertEquals(target,inspect(bytes,code=206,range="bytes 0-${bytes.lastIndex}/${bytes.size}")?.target)
        assertNull(inspect(player.toByteArray(),allowLink=false)?.target)
        assertNull(inspect(player.toByteArray(),last="http://example.org/watch")?.target)
        assertNull(inspect((player+" ".repeat(MediaDocument.MAX_PAGE)).toByteArray())?.target)
        for (link in listOf("https://127.0.0.1/a.mp4","http://example.org/plain.mp4","file:///a.mp4",
            "https://u:p@example.org/a.mp4","https://example.org/login/member.mp4",
            "https://example.org/film.html?url=x.mp4","https://example.org/page","https://example.org/x.mp4#part"))
            assertNull(inspect(player.replace("/clip/main.m3u8",link).toByteArray())?.target)
        for (body in listOf("<img src='$target'>","<script>const media='$target'</script>",
            "<a href='$target'>媒体</a>","<source src='$target'>","<video src='$target'></video><video src='/other.mp4'></video>",
            "<form></form><video src='$target'></video>","<iframe></iframe><video src='$target'></video>"))
            assertNull(inspect("<html>$body</html>".toByteArray())?.target)
    }

    @Test fun accessAndErrorDocumentsCannotPromoteIncidentalLinks() {
        for ((text,kind) in listOf(
            "<html><input type=password><video src='$target'></video></html>" to Kind.LOGIN,
            "<html>付费观看<video src='$target'></video></html>" to Kind.RIGHTS,
            "<html><title>链接失效</title></html>" to Kind.EXPIRED,
            """{"code":403,"url":"$target"}""" to Kind.RIGHTS,
            """{"needLogin":true,"url":"$target"}""" to Kind.LOGIN,
            """{"url":"$target"}""" to Kind.DATA,
            """[{"url":"$target"}]""" to Kind.DATA)) {
            val notice = requireNotNull(inspect(text.toByteArray()))
            assertEquals(kind,notice.kind)
            assertNull(notice.target)
            val error = MediaDocumentFailure(kind)
            assertSame(error,MediaDocumentFailure.find(IOException("wrapped",error)))
            assertFalse(error.toString().contains("example.org"))
        }
        assertNull(MediaDocumentFailure.find(IOException("ordinary")))
    }

    @Test fun privateTrafficAndCredentialsNeverBecomeDocumentNavigation() {
        val item = Playback(singleFilm("作品",direct,"site"),headers=mapOf("User-Agent" to "agent","Cookie" to "x",
            "Authorization" to "y","Referer" to direct,"X-Token" to "z"))
        assertEquals(mapOf("User-Agent" to "agent"),MediaDocument.pageHeaders(item))
        assertFalse(MediaDocument.permitsPage(item.copy(davRoot="https://example.org/")))
        assertFalse(MediaDocument.permitsPage(item.copy(cloudSource="private")))
        assertFalse(MediaDocument.permitsPage(item.copy(cacheId="cache")))
        assertFalse(MediaDocument.permitsPage(item.copy(live=true)))
        assertFalse(MediaDocument.permitsPage(Playback(singleFilm("作品","http://127.0.0.1/path","site"))))
    }
}
