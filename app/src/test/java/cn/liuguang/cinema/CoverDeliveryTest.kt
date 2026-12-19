package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CancellationException
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class CoverDeliveryTest {
    private val image = "https://img.example.com/poster.jpg"
    private val variants = image + "@Referer=https://origin.example.org/show/?session=sample@User-Agent=Film/1@Cookie=private"

    @Test fun localFetchUsesPermittedHintsButHistoryAndPeerDoNotReceiveThem() {
        val raw = Film("source","1","海报测试",picture=variants)
        val film = CoverArt.publicImages(raw,linked=false)
        val source = CoverArt.candidates(film,false).single()
        assertEquals(image,source.url)
        assertEquals("https://origin.example.org/show/",source.referer)
        assertEquals("Film/1",source.userAgent)
        assertFalse(source.toString().contains("origin"))
        assertEquals(image,film.picture)
        assertEquals(image,raw.bookmark().getString("vod_pic"))
        assertEquals(image,film.wire(false).getString("vod_pic"))
        assertNull(CoverArt.publicImages(raw,linked=true).artHints)
        assertFalse(CoverArt.candidates(film.copy(picture=image+"?v=next"),false).single().custom)
        assertFalse(film.toString().contains("Film/1"))
        assertNotEquals(source.key(true),source.key(false))
        assertNotEquals(source.key(true),source.copy(userAgent="Film/2").key(true))
        assertFalse(source.key(true).contains("Film/1"))
    }

    @Test fun publicArtSkipsInvalidCandidateAndFallsBackFromScaledToOriginal() {
        val original = "https://i0.hdslb.com/a.jpg"
        val film = Film("repo","1","cover",picture="http://127.0.0.1/1",wide=original,publicOnly=true)
        assertEquals(listOf(original+"@360w_480h_1c.webp",original),CoverArt.candidates(film,false).map { it.url })
        val other = film.copy(picture=original+"?signed=sample",wide=original+"?signed=sample")
        assertEquals(listOf(other.wide),CoverArt.candidates(other,true).map { it.url })
        assertTrue(CoverArt.candidates(film.copy(wide="content://local/private"),false).isEmpty())
        assertTrue(CoverArt.candidates(film.copy(wide="file:///android_asset/unknown"),false).isEmpty())
    }

    @Test fun badHeadersAreIgnoredAndIndependentFailuresDoNotLeak() {
        val source = CoverArt.parse(image+"@Referer=http://127.0.0.1/path@User-Agent=invalid\r\nvalue")
        assertNull(source.userAgent)
        assertNull(source.referer)
        assertNull(CoverArt.parse(image+"@Referer=https://user:secret@example.com/").referer)
        val other = source.copy(userAgent="OtherAgent")
        try {
            assertFalse(CoverArt.artworkFailed(source.key(true),CancellationException()))
            assertFalse(CoverArt.blocked(source.key(true)))
            assertTrue(CoverArt.artworkFailed(source.key(true),IOException()))
            assertTrue(CoverArt.blocked(source.key(true)))
            assertFalse(CoverArt.blocked(source.key(false)))
            assertFalse(CoverArt.blocked(other.key(true)))
            assertFalse(CoverArt.isHostCircuitOpen(image))
        } finally { CoverArt.clearCache() }
    }

    @Test fun publicOriginRejectsLoopbackBeforeSendingAnyBytes() {
        MockWebServer().use { host ->
            host.start(InetAddress.getByName("127.0.0.1"),0)
            host.enqueue(MockResponse().setBody("unexpected"))
            val request = Request.Builder().url("http://127.0.0.1:${host.port}/a")
                .header("X-LG-Public-Only","1").build()
            assertThrows(IOException::class.java) { CoverArt.transport.newCall(request).execute().close() }
            assertEquals(0,host.requestCount)
        }
    }

    @Test fun customHeadersStayAtOriginalHostAndNoReferrerRetryClosesPreviousResponse() {
        MockWebServer().use { host ->
            host.start(InetAddress.getByName("127.0.0.1"),0)
            host.enqueue(MockResponse().setResponseCode(302).setHeader("Location","http://127.0.0.1:${host.port}/other"))
            host.enqueue(MockResponse().setResponseCode(403))
            host.enqueue(MockResponse().setBody("image"))
            val request = Request.Builder().url("http://localhost:${host.port}/poster")
                .header("Referer","https://origin.example.org/test").header("User-Agent","Film/1").build()
            CoverArt.transport.newCall(request).execute().use { assertEquals(200,it.code) }
            assertEquals("https://origin.example.org/test",host.takeRequest().getHeader("Referer"))
            val next = host.takeRequest()
            assertNotEquals("Film/1",next.getHeader("User-Agent"))
            assertNotEquals("https://origin.example.org/test",next.getHeader("Referer"))
            assertNull(host.takeRequest().getHeader("Referer"))
        }
    }
}
