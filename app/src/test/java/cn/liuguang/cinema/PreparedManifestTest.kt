package cn.liuguang.cinema

import androidx.media3.common.MimeTypes
import cn.liuguang.cinema.player.PreparedManifest
import org.junit.Assert.*
import org.junit.Test

class PreparedManifestTest {
    private val url = "http://127.0.0.1:10190/proxy?do=test&site=example"

    @Test fun onlyTheExactSourceMayConsumeOriginalBytesOnce() {
        val body = "#EXTM3U\n#EXTINF:1.01,\nhttps://example.org/segment.ts".toByteArray()
        val first = requireNotNull(PreparedManifest.detect(url,body))
        assertEquals(MimeTypes.APPLICATION_M3U8,first.mime)
        assertNull(first.consume(url+"2"))
        assertArrayEquals(body,first.consume(url))
        assertNull(first.consume(url))
    }
    @Test fun staleBodiesCannotReplayAfterAPauseOrRetry() {
        var now = 0L
        val first = PreparedManifest(url,MimeTypes.APPLICATION_M3U8,"#EXTM3U".toByteArray()) { now }
        now = 10001L
        assertNull(first.consume(url))
        assertEquals(MimeTypes.APPLICATION_MPD,PreparedManifest.detect(url,"<?xml version=\"1.0\"?>\n<MPD xmlns=\"test\">".toByteArray())?.mime)
        assertNull(PreparedManifest.detect(url,"<html>#EXTM3U</html>".toByteArray()))
        assertNull(PreparedManifest.detect(url,"{\"url\":\"a.m3u8\"}".toByteArray()))
        assertNull(PreparedManifest.detect(url,ByteArray(2_097_153)))
    }

    @Test fun slowRadioLimitsOnlyFirstReadAndLeavesStreamIntact() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start(java.net.InetAddress.getByName("127.0.0.1"),0)
        try {
            val url = "http://127.0.0.1:${server.port}/station.mp3"
            val request = okhttp3.Request.Builder().url(url).build()
            fun stream() = okhttp3.mockwebserver.MockResponse().setHeader("Content-Type","audio/mpeg")
                .setHeader("icy-metaint","16000").setChunkedBody("audio sample",3)
            val http = okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).retryOnConnectionFailure(false).build()
            val icy = cn.liuguang.cinema.player.IcyStream
            server.enqueue(stream().setBodyDelay(600,java.util.concurrent.TimeUnit.MILLISECONDS))
            http.newCall(request).execute().use { delayed ->
                assertTrue(icy.matches(delayed))
                assertThrows(java.net.SocketTimeoutException::class.java) { icy.awaitAudio(delayed,80) }
            }
            assertEquals(1,server.requestCount)
            server.enqueue(stream())
            http.newCall(request).execute().use { r ->
                val body = checkNotNull(r.body)
                val before = body.source().timeout().timeoutNanos()
                icy.awaitAudio(r)
                assertEquals(before,body.source().timeout().timeoutNanos())
                assertEquals("audio sample",body.string())
            }
            val finite = okhttp3.mockwebserver.MockResponse().setBody("finite")
                .setHeader("Content-Type","audio/mpeg").setHeader("icy-metaint","16000")
            for ((index,case) in listOf(stream().setResponseCode(206),finite,
                stream().setHeader("Content-Type","video/mp4"),stream().removeHeader("icy-metaint")).withIndex()) {
                server.enqueue(case)
                http.newCall(request).execute().use { assertFalse("non-radio response $index",icy.matches(it)) }
            }
            server.enqueue(stream())
            val radio = checkNotNull(cn.liuguang.cinema.player.ManifestProbe.forUrl(url))
            http.newBuilder().addInterceptor(radio).build().newCall(request).execute().use {
                assertTrue(radio.transientBody)
                assertFalse(radio.captured)
                assertEquals("audio sample",it.body!!.string())
            }
            assertEquals(7,server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun onlyTheFinalCompleteResponseCanBeReplayedOnceOnContainerFailure() {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start(java.net.InetAddress.getByName("127.0.0.1"),0)
        try {
            val address = "http://127.0.0.1:${server.port}/watch?token=test"
            val base = "http://127.0.0.1:${server.port}/nested/current"
            val missing = androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
            val probe = requireNotNull(cn.liuguang.cinema.player.ManifestProbe.forUrl(address))
            val http = okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).addInterceptor(probe).build()
            val request = okhttp3.Request.Builder().url(address).build()
            val list = "#EXTM3U\n#EXTINF:2,\nsegment.ts\n#EXT-X-ENDLIST\n"
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(302).setHeader("Location",base))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setChunkedBody(list,7))
            http.newCall(request).execute().use { assertEquals(list,it.body!!.string()) }
            assertNull(probe.take(base,missing))
            assertNull(probe.take(address,androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
            val seed = requireNotNull(probe.take(address,missing))
            assertNull(probe.take(address,missing))
            assertEquals(base,seed.responseAddress)
            assertEquals(MimeTypes.APPLICATION_M3U8,seed.mime)
            assertArrayEquals(list.toByteArray(),seed.consume(address))
            assertEquals(2,server.requestCount)
            for (invalid in listOf(
                okhttp3.mockwebserver.MockResponse().setResponseCode(403).setBody(list),
                okhttp3.mockwebserver.MockResponse().setBody("<html>$list</html>"),
                okhttp3.mockwebserver.MockResponse().setResponseCode(206).setBody(list)
                    .setHeader("Content-Range","bytes 0-${list.length-1}/9999"),
                okhttp3.mockwebserver.MockResponse().setBody(list + "a".repeat(PreparedManifest.MAX_BYTES))
            )) {
                server.enqueue(invalid)
                http.newCall(request).execute().use { it.body!!.bytes() }
                assertNull(probe.take(address,missing))
            }
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(list))
            http.newCall(request.newBuilder().header("Range","bytes=10-").build()).execute().close()
            assertNull(probe.take(address,missing))
        } finally { server.shutdown() }
    }
}
