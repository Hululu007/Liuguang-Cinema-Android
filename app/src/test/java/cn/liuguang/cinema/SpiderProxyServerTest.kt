package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.ProxyReply
import cn.liuguang.cinema.catalog.SpiderProxyServer
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SpiderProxyServerTest {
    private fun open(port: Int, query: String, headers: String = "", done: Boolean = true) =
        Socket("127.0.0.1",port).apply {
            soTimeout = 3000
            val end = if (done) "\r\n" else ""
            getOutputStream().write("GET /proxy?do=$query HTTP/1.1\r\nHost: localhost\r\n$headers$end".toByteArray())
        }

    private fun fetch(port: Int, query: String = "next", headers: String = "") =
        open(port,query,headers).use { it.getInputStream().bufferedReader().readText() }

    @Test fun closingInvalidatesOwnershipAndUnblocksPartialHeaders() {
        val calls = AtomicInteger()
        val server = SpiderProxyServer { _,_ -> calls.incrementAndGet(); ProxyReply() }
        server.use {
            val port = server.start()
            val route = SpiderProxyServer.bound("proxy://do=seg",port,"old").toHttpUrl()
            assertTrue(server.owns(route,"old"))
            open(port,"pending",done=false).use { client ->
                server.close()
                assertFalse(server.owns(route,"old"))
                assertEquals(0,server.port)
                assertEquals(-1,try { client.getInputStream().read() } catch (_: java.net.SocketException) { -1 })
                assertEquals(0,calls.get())
            }
        }
    }

    @Test fun invalidFramingDoesNotReachTheHandlerOrBreakTheNextRequest() {
        val calls = AtomicInteger()
        SpiderProxyServer { _,headers ->
            calls.incrementAndGet()
            ProxyReply(body = (headers["range"] + ":" + headers["user-agent"]).toByteArray())
        }.use { server ->
            val port = server.start()
            for (bad in listOf("Range: bytes=0-1\r\nRange: bytes=1-2\r\n",
                    "X: " + "x".repeat(8200) + "\r\n", "Bad header\r\n", "Transfer-Encoding: chunked\r\n",
                    "Content-Length: 2\r\n")) {
                val result = fetch(port,"bad",bad)
                assertFalse(result.contains("200 OK"))
            }
            assertEquals(0,calls.get())
            val good = fetch(port,"long&arg="+"a".repeat(10000),"Range: bytes=33-44\r\nUser-Agent: Player\r\n")
            assertTrue(good.endsWith("bytes=33-44:Player"))
            assertEquals(1,calls.get())
        }
    }

    @Test fun clientLeavingCancelsOnlyItsPendingCall() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        SpiderProxyServer { params,_ ->
            if (params["do"] == "slow") {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            } else ProxyReply(body="live".toByteArray())
        }.use { server ->
            val port = server.start()
            open(port,"slow").use { client ->
                withTimeout(3000) { entered.await() }
                assertTrue(fetch(port).endsWith("live"))
                client.setSoLinger(true,0)
            }
            withTimeout(3000) { cancelled.await() }
            assertTrue(fetch(port).endsWith("live"))
        }
    }

    @Test fun closeCancelsEveryReaderWithoutStoppingAnotherServer() = runBlocking {
        val entered = CountDownLatch(3)
        val cancelled = CountDownLatch(3)
        SpiderProxyServer { _,_ ->
            entered.countDown()
            try { awaitCancellation() } finally { cancelled.countDown() }
        }.use { old ->
            SpiderProxyServer { _,_ -> ProxyReply(body="current".toByteArray()) }.use { current ->
                val port = old.start()
                val clients = List(3) { open(port,"seg&id=$it") }
                try {
                    assertTrue(entered.await(3,TimeUnit.SECONDS))
                    val other = current.start()
                    old.close()
                    assertTrue(cancelled.await(3,TimeUnit.SECONDS))
                    assertTrue(fetch(other).endsWith("current"))
                    assertTrue(runCatching { old.start() }.isFailure)
                } finally { clients.forEach { it.close() } }
            }
        }
    }

    @Test fun disconnectDuringResponseDoesNotEscapeTheWorker() {
        val ready = CountDownLatch(1)
        val left = CountDownLatch(1)
        SpiderProxyServer { params,_ ->
            if (params["do"]=="large") {
                ready.countDown()
                left.await(3,TimeUnit.SECONDS)
                ProxyReply(body=ByteArray(512*1024))
            } else ProxyReply(body="fresh".toByteArray())
        }.use { server ->
            val port = server.start()
            open(port,"large").use { client ->
                assertTrue(ready.await(3,TimeUnit.SECONDS))
                client.setSoLinger(true,0)
            }
            left.countDown()
            assertTrue(fetch(port).endsWith("fresh"))
        }
    }
}
