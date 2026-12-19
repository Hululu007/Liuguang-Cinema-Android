package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PreparedManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativePlaylistTest {
    private val site = Site("https://catalog.example/box","site","影片",3,"csp_Media",jar="https://cdn.example/lib.jar")
    private val item = Playback(singleFilm("测试","item",site.hash))
    private val image = "https://cdn.example/p/img.jpg?part=1"
    private val token = "aB-0123456789_".repeat(8)
    private fun read(doc: JSONObject,source: Site=site) =
        EpisodeAddress.extract(source,item,"id",doc.toString())
    private fun direct(value: String) = JSONObject().put("parse",0).put("jx",0).put("url",value)

    @Test fun onlyAnExplicitDirectLocalSlotCanSuggestAnAlternative() {
        val candidate = read(direct(image))
        assertTrue(candidate.choices.isEmpty())
        assertEquals(image,candidate.unsupportedDirect)
        assertTrue(NativePlaylist.candidate(image))
        assertTrue(NativePlaylist.isOpaque(requireNotNull(read(direct(token)).unsupportedDirect)))
        for (url in listOf("file:///tmp/img.jpg","http://127.0.0.1/a.jpg","https://cdn.example/qrcode.png",
            "https://cdn.example/signin/img.jpg",image+"#part","https://cdn.example/a.html")) {
            assertFalse(NativePlaylist.candidate(url))
            assertFalse(NativePlaylist.isOpaque(url))
        }
        for ((name,value) in listOf("code" to 403,"status" to 429,"msg" to "需要登录","parse" to 1,
            "type" to "page","jx" to 1,"permission" to false,"auth" to "required","needLogin" to true,
            "unknown" to "custom","error" to "failed","success" to false)) {
            val doc = direct(token).put(name,value)
            assertNull(name,NativePlaylist.directValue(site,doc))
        }
        assertNull(read(direct(token),site.copy(fromPeer=true)).unsupportedDirect)
        assertNull(read(JSONObject().put("url",image)).unsupportedDirect)
        assertFalse(NativePlaylist.isOpaque("https://example.org/"+token))
        assertFalse(NativePlaylist.isOpaque("abc"))
        assertFalse(NativePlaylist.isOpaque("a".repeat(99)))
        assertThrows(SitePlaybackInteractionException::class.java) {
            read(direct(image).put("type","qr").put("imageUrl","https://cdn.example/login.jpg"))
        }
    }

    @Test fun verifyTheBodyAndReuseTheManifestWithoutCredentialsOrASecondGet() = runBlocking {
        val body = "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\nseg.ts\n#EXT-X-ENDLIST".toByteArray()
        val finalUrl = "https://videos.example/redirect/list.jpg"
        val hints = mapOf("User-Agent" to "test","Cookie" to "secret","Authorization" to "local","X-Token" to "private")
        var count = 0
        val result = NativePlaylist.load(image,hints) { target,headers ->
            count++
            assertEquals(image,target)
            assertEquals(mapOf("User-Agent" to "test"),headers)
            WebResult(body,Headers.Builder().build(),finalUrl)
        }
        val manifest = requireNotNull(result)
        assertEquals(1,count)
        assertEquals(finalUrl,manifest.responseAddress)
        assertArrayEquals(body,manifest.consume(image))
        assertNull(manifest.consume(image))
        for (answer in listOf(WebResult(body,Headers.Builder().build(),image,403),
            WebResult(body,Headers.Builder().build(),image,206),
            WebResult(body,Headers.Builder().add("Content-Range","bytes 0-99/256").build(),image),
            WebResult(body,Headers.Builder().build(),"http://localhost/private.jpg"),
            WebResult(ByteArray(PreparedManifest.MAX_BYTES+1),Headers.Builder().build(),image),
            WebResult(byteArrayOf(-1,-40,-1,0,1,2,3,4),Headers.Builder().build(),image),
            WebResult("<html>not media</html>".toByteArray(),Headers.Builder().build(),image))) {
            assertNull(NativePlaylist.load(image,hints) { _,_ -> answer })
        }
        assertNull(NativePlaylist.load("https://cdn.example/login.jpg",hints) { _,_ -> error("no request") })
        try {
            NativePlaylist.load(image,hints) { _,_ -> throw CancellationException() }
            fail("cancelled fetch")
        } catch (_: CancellationException) { }
        Unit
    }
}
