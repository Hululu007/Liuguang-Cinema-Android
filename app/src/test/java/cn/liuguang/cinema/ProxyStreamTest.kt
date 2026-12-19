package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ProxyStreamTest {
    private val prefix = byteArrayOf(70,76,86,1,5,0,0,0,9)

    @Test fun requiresACompleteHeaderAndNeverConsumesAnOrdinarySegment() {
        fun check(bytes: ByteArray,status: Int=200,type: String=LiveFlv.MIME, live: Boolean=false) {
            val fragmented = object: ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b,off,minOf(len,1))
            }
            BufferedInputStream(fragmented,2).use { stream ->
                if (live) {
                    assertArrayEquals(bytes.copyOfRange(0,9),LiveFlv.header(stream,status,type))
                    assertArrayEquals(bytes.copyOfRange(9,bytes.size),stream.readBytes())
                } else {
                    assertNull(LiveFlv.header(stream,status,type))
                    assertArrayEquals(bytes,stream.readBytes())
                }
            }
        }
        for (size in 0..8) check(prefix.copyOf(size))
        for (i in prefix.indices) check(prefix.copyOf().also { it[i]=7 })
        check(prefix,206)
        check(prefix,404)
        check(prefix,type="application/vnd.apple.mpegurl")
        check("#EXTM3U\n".toByteArray())
        check(prefix+byteArrayOf(1,2,3),type="application/octet-stream",live=true)
        check(prefix.copyOf().also { it[4]=4 },type="video/flv",live=true)
        check(prefix.copyOf().also { it[4]=1 },type="Video/X-FLV; charset=UTF-8",live=true)
    }

    private fun request(port: Int, verb: String = "GET") = Socket("127.0.0.1",port).apply {
        soTimeout = 3000
        getOutputStream().write("$verb /proxy?do=channel&site=owner HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
    }

    private fun readHeaders(stream: java.io.InputStream): String {
        val text = StringBuilder()
        while (text.length < 2048 && !text.endsWith("\r\n\r\n")) {
            val value = stream.read()
            check(value >= 0)
            text.append(value.toChar())
        }
        return text.toString()
    }

    @Test fun liveStartsBeforeEofAndReleasesOnDecoderLeaveOrSessionCancellation() {
        for (cancelSession in listOf(true,false)) {
            val stopped = CountDownLatch(1)
            val closed = AtomicInteger()
            val relay = AtomicReference<ProxyStream>()
            val payload = ByteArray(131077) { (it*13).toByte() }
            SpiderProxyServer { _,_ ->
                currentCoroutineContext()[ProxyStream]?.let { reader ->
                    relay.set(reader)
                    check(reader.attach({ closed.incrementAndGet(); stopped.countDown() }) { output ->
                        for (i in payload.indices step 4096) output.write(payload,i,minOf(4096,payload.size-i))
                        awaitCancellation()
                    })
                    check(!reader.attach({ error("duplicate") }) { error("duplicate") })
                }
                ProxyReply(200,LiveFlv.MIME,mapOf("Content-Length" to "9","Content-Range" to "bytes 0-8/9"),prefix)
            }.use { server ->
                val port = server.start()
                request(port,"HEAD").use { socket ->
                    val text = socket.getInputStream().bufferedReader().readText()
                    assertTrue(text.startsWith("HTTP/1.1 200"))
                    assertTrue(text.endsWith("\r\n\r\n"))
                    assertFalse(text.contains("Content-Length",true))
                }
                assertNull(relay.get())
                request(port).use { socket ->
                    val input = socket.getInputStream().buffered()
                    val header = readHeaders(input)
                    assertTrue(header.startsWith("HTTP/1.1 200"))
                    assertTrue(header.contains(LiveFlv.MIME))
                    assertFalse(header.contains("Content-Length",true))
                    assertFalse(header.contains("Content-Range",true))
                    val bytes = ByteArray(prefix.size+payload.size)
                    java.io.DataInputStream(input).readFully(bytes)
                    assertArrayEquals(prefix+payload,bytes)
                    assertTrue(relay.get().flowing())
                    if (cancelSession) {
                        relay.get().lease.cancel()
                        assertEquals(-1,input.read())
                    }
                }
                assertTrue(stopped.await(3,TimeUnit.SECONDS))
                assertEquals(1,closed.get())
                assertFalse(relay.get().attached)
                request(port,"HEAD").use { socket ->
                    assertTrue(readHeaders(socket.getInputStream()).startsWith("HTTP/1.1 200"))
                }
            }
        }
    }

    @Test fun onlyAuthenticatedStreamWithConfirmedSignatureCanSendAnOpenBody() {
        val release = CountDownLatch(1)
        SpiderProxyServer { _,_ ->
            check(currentCoroutineContext()[ProxyStream]!!.attach(release::countDown) { error("not a live body") })
            ProxyReply(200,LiveFlv.MIME,body="bad stream".toByteArray())
        }.use { server ->
            request(server.start()).use { socket ->
                val data = socket.getInputStream().bufferedReader().readText()
                assertTrue(data.startsWith("HTTP/1.1 502"))
                assertFalse(data.contains("bad stream"))
            }
            assertTrue(release.await(3,TimeUnit.SECONDS))
        }
    }

    @Test fun streamingBodyKeepsRuntimeLeasedWithoutBlockingNewQueries() {
        val releases = AtomicInteger()
        val lru = RuntimeLru<String>(1) { releases.incrementAndGet() }
        val active = lru.acquire("site","channel") { "original" }
        active.releaseLane()
        val next = java.util.concurrent.CompletableFuture.supplyAsync {
            val lease = lru.acquire("site","channel") { "unexpected" }
            try { lease.value } finally { lease.release() }
        }
        try {
            assertEquals("original",next.get(2,TimeUnit.SECONDS))
            lru.closeAll()
            assertEquals(0,releases.get())
        } finally { active.release() }
        assertEquals(1,releases.get())
    }
}
