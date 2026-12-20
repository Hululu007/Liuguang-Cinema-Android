package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryMedia
import cn.liuguang.cinema.catalog.ProxyReply
import cn.liuguang.cinema.catalog.ProxyStream
import cn.liuguang.cinema.catalog.SpiderProxyServer
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.*
import org.junit.Test

class DirectoryMediaTest {
    @Test fun proxyPreflightIsReservedForManifestEvidence() {
        assertFalse(DirectoryMedia.playlist(mapOf("do" to "read","token" to "playlist.m3u8")))
        assertFalse(DirectoryMedia.playlist(mapOf("do" to "file","url" to "https://media.test/item.mpd.mp4")))
        assertTrue(DirectoryMedia.playlist(mapOf("do" to "m3u8")))
        assertTrue(DirectoryMedia.playlist(mapOf("url" to "https://media.test/live.MPD?sig=test")))
    }

    @Test fun streamLengthUsesOnlyConsistentFraming() {
        fun length(status: Int = 206, type: String = "video/mp4", vararg headers: Pair<String,String>) =
            DirectoryMedia.length(status,type,mapOf(*headers))
        val range = "Content-Range" to "bytes 12-90011/90012"
        assertEquals(-1L,length(200))
        assertEquals(90000L,length(206,"video/mp4",range))
        assertEquals(90000L,length(206,"application/octet-stream",range,"content-length" to "90000"))
        assertNull(length(200,"video/mp4",range))
        assertNull(length(206,"video/mp4",range,"content-length" to "42"))
        assertNull(length(206,"video/mp4",range,"CONTENT-LENGTH" to "90000","Content-Length" to "90000"))
        assertNull(length(206,"video/mp4","Content-Range" to "bytes 0-9223372036854775807/*"))
        assertNull(length(206,"video/mp4","Content-Range" to "bytes 0-9/9"))
        assertNull(length(206,"video/mp4",range,"Content-Encoding" to "gzip"))
        assertNull(length(206,"audio/mpegurl",range))
        assertNull(length(206,"text/html",range))
        assertNull(length(200,"video/mp4","Content-Length" to "-2"))
    }

    @Test fun sniffLeavesTheFirstByteAndLongResponsesUseExactlyTheDeclaredSize() {
        for (prefix in listOf("#EXTM3U","  <MPD","\uFEFF#EXTM3U","[1]","{}")) {
            val source = prefix.byteInputStream().buffered()
            assertFalse(DirectoryMedia.binary(source,-1))
            assertArrayEquals(prefix.toByteArray(),source.readBytes())
        }
        val bytes = ByteArray(74000) { it.toByte() }
        val target = ByteArrayOutputStream()
        val source = bytes.inputStream().buffered()
        assertTrue(DirectoryMedia.binary(source,73000))
        DirectoryMedia.copy(source,target,73000)
        assertArrayEquals(bytes.copyOf(73000),target.toByteArray())
        assertEquals(1000,source.available())
        assertThrows(EOFException::class.java) { DirectoryMedia.copy(source,target,1001) }
    }

    @Test fun openClosedClippedAndSuffixRangesMatchOnlyTheirOriginalCoordinates() {
        fun frame(value: String) = requireNotNull(DirectoryMedia.frame(206,"video/mp4",mapOf("Content-Range" to value)))
        val end = frame("bytes 10-19/20")
        for (request in listOf("bytes=10-19","bytes=10-","bytes=10-99","BYTES=-10"))
            assertTrue(request,end.matches(request))
        for (request in listOf(null,"bytes=-0","bytes=-11","bytes=11-","bytes=9-19","bytes=10-18","bytes=20-",
            "bytes=10-19,21-22","bytes=99999999999999999999-")) assertFalse(end.matches(request))
        val middle = frame("bytes 10-18/20")
        assertTrue(middle.matches("bytes=10-18"))
        assertFalse(middle.matches("bytes=10-"))
        assertFalse(middle.matches("bytes=-9"))
        assertTrue(frame("bytes 0-19/20").matches("bytes=-42"))
        val unknown = frame("bytes 10-19/*")
        assertTrue(unknown.matches("bytes=10-"))
        assertTrue(unknown.matches("bytes=10-19"))
        assertFalse(unknown.matches("bytes=-10"))
        assertFalse(unknown.matches("bytes=10-20"))
        assertTrue(frame("bytes 99-99/100").matches("bytes=99-"))
        assertTrue(frame("bytes 99-99/*").matches("bytes=99-"))
        assertFalse(frame("bytes 98-99/*").matches("bytes=99-"))
        val whole = requireNotNull(DirectoryMedia.frame(200,"audio/mpeg",emptyMap()))
        assertTrue(whole.matches(null))
        assertTrue(whole.matches("bytes=123-"))
    }

    @Test fun onlyValidatedLiveHeadersIgnoreOldRangesAndAllowEquivalentFlvTypes() {
        val old = mapOf("Content-Length" to "9","Content-Range" to "bytes 0-8/9")
        val prefix = byteArrayOf(70,76,86,1,5,0,0,0,9)
        SpiderProxyServer { params,_ ->
            val type = when (params["do"]) {
                "video" -> "video/flv"
                "legacy" -> "Application/X-FLV; charset=utf-8"
                "generic" -> "application/octet-stream"
                "conflict" -> "text/html"
                else -> "video/x-flv"
            }
            ProxyReply(200,"video/x-flv",old + ("Content-Type" to type),
                if (params["do"] == "invalid") prefix.copyOf(8) else prefix)
        }.use { server ->
            val port = server.start()
            fun head(kind: String) = request(port,kind,method="HEAD").use { it.getInputStream().reader().readText() }
            for (kind in listOf("video","legacy","generic","canonical")) {
                val reply = head(kind)
                assertTrue(reply.startsWith("HTTP/1.1 200"))
                assertFalse(reply.contains("Content-Length",true))
                assertFalse(reply.contains("Content-Range",true))
            }
            assertTrue(head("conflict").startsWith("HTTP/1.1 502"))
            assertTrue(head("invalid").startsWith("HTTP/1.1 502"))
        }
    }

    @Test fun componentMapsAndProxyFramesCannotHideConflictingHeaders() {
        val fields = linkedMapOf<String,String>()
        DirectoryMedia.addHeader(fields,"Content-Length",listOf("10"))
        assertEquals("10",fields["Content-Length"])
        for ((key,value) in listOf("content-length" to "10","Content-Length" to "11",
            "Content-Range" to listOf("bytes 1-10/11","bytes 2-11/12"),"Content-Range " to "bytes 1-10/11",
            "Transfer-Encoding" to "chunked\r\n", "Content-Encoding" to "x".repeat(4097))) {
            assertThrows(IOException::class.java) { DirectoryMedia.addHeader(fields,key,value) }
        }
        repeat(63) { DirectoryMedia.addHeader(fields,"X-$it","value") }
        assertThrows(IOException::class.java) { DirectoryMedia.addHeader(fields,"Content-Range","bytes 1-10/11") }
        val range = mapOf("Content-Range" to "bytes 1-10/11")
        val chunked = range + ("Transfer-Encoding" to "chunked")
        assertEquals(10L,DirectoryMedia.length(206,"video/mp4",chunked))
        assertNull(DirectoryMedia.frame(206,"video/mp4",chunked + ("Content-Length" to "10")))
        assertNull(DirectoryMedia.frame(206,"video/mp4",range + ("CONTENT-RANGE" to "bytes 1-10/11")))
        assertNull(DirectoryMedia.frame(206,"video/mp4",range + ("Content-Type" to "text/html")))
        assertNull(DirectoryMedia.frame(206,"multipart/byteranges",range))
        assertNull(DirectoryMedia.frame(206,"application/octet-stream",range + ("Content-Encoding" to "gzip")))
        assertNull(DirectoryMedia.frame(200,"text/html",mapOf("Content-Length" to "1, 1")))
    }

    @Test fun seekDoesNotSniffRandomDocumentPrefixesOrConsumeSmallFrames() {
        for (prefix in listOf("#EXTM3U","[0]","{","<"," ".repeat(64))) {
            val input = prefix.byteInputStream().buffered()
            assertFalse(DirectoryMedia.binary(input,65536,1))
            assertTrue(DirectoryMedia.binary(input,65537,1))
            assertTrue(DirectoryMedia.binary(input,17L*1024*1024,8192))
            assertFalse(DirectoryMedia.binary(input,17L*1024*1024,0))
            assertArrayEquals(prefix.toByteArray(),input.readBytes())
        }
    }

    private fun request(port: Int,query: String,range: String? = null,method: String = "GET") =
        Socket("127.0.0.1",port).apply {
            soTimeout = 5000
            val header = range?.let { "Range: $it\r\n" }.orEmpty()
            getOutputStream().write("$method /proxy?do=$query HTTP/1.1\r\nHost: localhost\r\n$header\r\n".toByteArray())
        }

    @Test fun loopbackRejectsMismatchedSmallFramesAndPreservesRangedPlaylistBytes() {
        val calls = AtomicInteger()
        val data = "#EXTM3U\r\nproxy://do=child\r\n".toByteArray()
        val end = data.size + 9
        val headers = mapOf("Content-Range" to "bytes 10-$end/${end+1}")
        SpiderProxyServer { params,_ ->
            calls.incrementAndGet()
            when (params["do"]) {
                "full" -> ProxyReply(200,"application/vnd.apple.mpegurl",mapOf("Content-Length" to "${data.size}"),data)
                "short" -> ProxyReply(206,"video/mp2t",headers,data.copyOf(data.size-1))
                "wrong" -> ProxyReply(206,"video/mp2t",headers + ("Content-Length" to "3"),data)
                "dual" -> ProxyReply(206,"video/mp2t",headers + mapOf("Content-Length" to "${data.size}",
                    "Transfer-Encoding" to "chunked"),data)
                else -> ProxyReply(206,"video/mp2t",headers,data)
            }
        }.use { server ->
            val port = server.start()
            fun fetch(query: String,range: String? = "bytes=10-",method: String = "GET") =
                request(port,query,range,method).use { it.getInputStream().reader().readText() }
            for (bad in listOf("bytes=-0","bytes=1-2,5-6","bytes=20-10","bytes=9223372036854775808-","invalid"))
                assertTrue(fetch("part",bad).startsWith("HTTP/1.1 400"))
            assertTrue(fetch("part&range=bytes%3D1-").startsWith("HTTP/1.1 400"))
            assertEquals(0,calls.get())
            for (bad in listOf("wrong","short","dual")) assertTrue(fetch(bad).startsWith("HTTP/1.1 502"))
            assertTrue(fetch("part",null).startsWith("HTTP/1.1 502"))
            assertTrue(fetch("part","bytes=11-").startsWith("HTTP/1.1 502"))
            val response = fetch("part","bytes=-${data.size}")
            assertTrue(response.startsWith("HTTP/1.1 206"))
            assertEquals(String(data),response.substringAfter("\r\n\r\n"))
            assertTrue(fetch("part","bytes=10-$end","HEAD").endsWith("\r\n\r\n"))
            val playlist = fetch("full",null)
            val rewritten = playlist.substringAfter("\r\n\r\n")
            assertTrue(rewritten.contains("http://127.0.0.1:$port/proxy?do=child"))
            assertTrue("Content-Length: ${rewritten.toByteArray().size}\r\n" in playlist)
        }
    }

    @Test fun nonzeroSeventeenMiBSeekStreamsTheWholeResponse() {
        val size = 17 * 1024 * 1024
        val source = object : InputStream() {
            var remaining = size
            override fun read(): Int = if (remaining-- > 0) '#'.code else -1
            override fun read(bytes: ByteArray,off: Int,len: Int): Int {
                if (remaining == 0) return -1
                val count = minOf(len,remaining)
                bytes.fill('#'.code.toByte(),off,off+count)
                remaining -= count
                return count
            }
        }.buffered()
        val headers = mapOf("Content-Range" to "bytes 1-$size/${size+1}")
        SpiderProxyServer { _,request ->
            val frame = requireNotNull(DirectoryMedia.frame(206,"video/mp4",headers))
            check(frame.matches(request["range"]) && frame.stream)
            check(DirectoryMedia.binary(source,frame.bytes,requireNotNull(frame.start)))
            val stream = requireNotNull(currentCoroutineContext()[ProxyStream])
            check(stream.attach(source::close) { output -> DirectoryMedia.copy(source,output,frame.bytes) })
            ProxyReply(206,"video/mp4",headers,progressive=true)
        }.use { server ->
            request(server.start(),"progressive","bytes=1-").use { socket ->
                val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                assertTrue(reader.readLine().startsWith("HTTP/1.1 206"))
                val fields = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                assertTrue("Content-Length: $size" in fields)
                val buffer = CharArray(64*1024)
                var received = 0
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    assertEquals('#',buffer[0])
                    assertEquals('#',buffer[count-1])
                    received += count
                }
                assertEquals(size,received)
            }
        }
    }
}
