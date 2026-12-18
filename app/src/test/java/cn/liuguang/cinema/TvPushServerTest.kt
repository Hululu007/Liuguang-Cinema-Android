package cn.liuguang.cinema

import cn.liuguang.cinema.data.TvPushServer
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class TvPushServerTest {
    private val limit = 524_288
    private val received = CopyOnWriteArrayList<TvPushServer.PushItem>()
    private val server = TvPushServer(0) { item ->
        received += item
        TvPushServer.PushResult(true,"已接收")
    }
    private val url = "http://127.0.0.1:${server.start(bindLoopbackOnly = true)}/api/push"
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(8,TimeUnit.SECONDS).build()
    @After fun close() {
        server.stop()
        client.connectionPool.evictAll()
    }

    private fun json(text: String,name: String = "abc.json",token: String = server.token,type: String = "file") =
        JSONObject().put("token",token).put("type",type).put("content",text).put("name",name)
            .toString().toByteArray(Charsets.UTF_8)

    private fun post(bytes: ByteArray,query: String = ""): Int {
        val body = bytes.toRequestBody("application/json; charset=utf-8".toMediaType())
        return client.newCall(Request.Builder().url(url+query).post(body).build()).execute().use { response ->
            assertEquals(response.isSuccessful,JSONObject(response.body!!.string()).getBoolean("ok"))
            response.code
        }
    }

    private fun rawStatus(headers: String,payload: String = "",closeInput: Boolean = false): Int =
        java.net.Socket("127.0.0.1",server.port).use { socket ->
            socket.soTimeout = 3000
            val head = "POST /api/push?t=${server.token} HTTP/1.1\r\nHost: localhost\r\n$headers\r\n\r\n"
            socket.getOutputStream().write((head+payload).toByteArray())
            if (closeInput) socket.shutdownOutput()
            socket.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
        }

    @Test fun countsUtf8BytesBeforeTrimmingAndPreservesQuotedFileContent() {
        val prefix = "中文🎞️\"片单\"\\路径\r\n\t"
        val n = (limit-prefix.toByteArray().size)/3
        val data = prefix+"影".repeat(n)+" ".repeat(limit-prefix.toByteArray().size-3*n)
        assertEquals(limit,data.toByteArray().size)
        assertTrue(json(data).size > limit)
        assertEquals(200,post(json(data,"电视《片单》.json")))
        assertEquals(data,received.single().content)
        assertEquals("电视《片单》.json",received.single().name)
        for (type in listOf("file","repo","media")) {
            assertEquals(413,post(json(data+" ",type=type)))
            assertEquals(413,post(json("界".repeat(limit/3+1),type=type)))
        }
        assertEquals(1,received.size)
    }

    @Test fun escapedControlCharactersAndUnicodeCanOccupySixBytesEach() {
        val text = "a"+"\u0001".repeat(limit-2)+"b"
        val wire = json(text)
        assertTrue(wire.size >= limit*6)
        assertEquals(200,post(wire))
        assertEquals(text,received.single().content)
        val escaped = "{\"type\":\"file\",\"content\":\""+"\\u0061".repeat(limit)+"\"}"
        assertEquals(200,post(escaped.toByteArray(),"?t="+server.token))
        assertEquals("a".repeat(limit),received.last().content)
        assertEquals(413,post(json(text+"b")))
        assertEquals(2,received.size)
    }

    @Test fun rejectsWrongOrMissingTokensAndMalformedBodiesWithoutDispatching() {
        assertEquals(403,post(json("file",token="INVALID")))
        assertEquals(403,post(json("file",token="INVALID"),"?t="+server.token))
        assertEquals(403,post(json("file"),"?t=WRONG"))
        assertEquals(403,post("""{"content":"file"}""".toByteArray()))
        val query = "?t="+server.token
        for (invalid in listOf("""{"content":1}""","""{"content":" "}""","""{"content":"one","content":"two"}""",
            """{"content":"a"}[]""","""{"content":"\uD800"}""")) {
            assertEquals(400,post(invalid.toByteArray(),query))
        }
        val malformed = "{\"content\":\"".toByteArray()+byteArrayOf(0xff.toByte())+"\"}".toByteArray()
        assertEquals(400,post(malformed,query))
        assertTrue(received.isEmpty())
    }

    @Test fun refusesIncompleteOrUnboundedBodiesEvenWhenJsonPrefixLooksValid() {
        val doc = json("valid").decodeToString()
        assertEquals(400,rawStatus("Content-Length: "+(doc.length+100),doc,true))
        assertEquals(400,rawStatus("Content-Length: 3\r\nContent-Length: 6"))
        assertEquals(400,rawStatus("Transfer-Encoding: chunked\r\nContent-Length: 10"))
        assertEquals(400,rawStatus("Content-Length: -1"))
        assertEquals(413,rawStatus("Content-Length: 999999999999999999999999999999999"))
        assertEquals(413,rawStatus("Content-Length: "+(limit*6+4097)))
        assertTrue(received.isEmpty())
    }

    @Test fun browserAndServerShareByteLimitsAndSupportBothTokenLocations() {
        client.newCall(Request.Builder().url(server.urlFor("127.0.0.1")).build()).execute().use { response ->
            val html = response.body!!.string()
            assertTrue(html.contains("MAX_CONTENT_BYTES=$limit"))
            assertTrue(html.contains("MAX_BODY_BYTES="+(limit*6+4096)))
            assertTrue(html.contains("f.size>MAX_CONTENT_BYTES"))
            assertTrue(html.contains("byteSize(content)>MAX_CONTENT_BYTES"))
        }
        assertEquals(200,post(json("x".repeat(limit-1))))
        assertEquals(200,post("""{"content":"片单"}""".toByteArray(),"?t="+server.token))
        assertEquals(2,received.size)
    }

    @Test fun fileExactly512KiBDoesNotPayForEnvelope() {
        val file = "a".repeat(limit)
        val body = json(file)
        assertEquals(524_353,body.size)
        assertEquals(200,post(body))
        assertEquals(file,received.single().content)
    }

    @Test fun closingTvOnNavigationKeepsOnlyTheAcceptedReceiptAndInvalidatesItsQr() {
        lateinit var target: TvPushServer
        target = TvPushServer(0) {
            received += it
            target.stop()
            TvPushServer.PushResult(true,"已打开")
        }
        try {
            val initial = target.token
            fun submit(token: String): Int {
                val endpoint = "http://127.0.0.1:${target.start(true)}/api/push"
                val body = json("https://example.invalid/节目",token=token,type="media").toRequestBody()
                return client.newCall(Request.Builder().url(endpoint).post(body).build()).execute().use {
                    assertEquals(it.isSuccessful,JSONObject(it.body!!.string()).getBoolean("ok"))
                    it.code
                }
            }
            assertEquals(200,submit(initial))
            assertNotEquals(initial,target.token)
            assertEquals(403,submit(initial))
            assertEquals(200,submit(target.token))
            assertEquals(2,received.size)
        } finally { target.stop() }
    }

    @Test fun exactEnvelopeBoundaryAndDuplicateQueryTokens() {
        val item = json("片单")
        val wireLimit = limit*6+4096
        val padded = ByteArray(wireLimit) { 32 }
        item.copyInto(padded)
        assertEquals(200,post(padded))
        assertEquals(413,rawStatus("Content-Length: "+(wireLimit+1)))
        assertEquals(403,post(item,"?t=${server.token}&t=${server.token}"))
        assertEquals(1,received.size)
    }

    @Test fun stalledDecodeSharesABudgetAndReleasesItEvenOnTruncation() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val body = object : java.io.InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    finish.await(3,TimeUnit.SECONDS)
                    return -1
                }
            }
            val headers = "POST /api/push?t=${server.token} HTTP/1.1\r\nContent-Length: ${limit*6+4096}\r\n\r\n"
            val request = requireNotNull(cn.liuguang.cinema.data.LocalHttpRequest.read(headers.byteInputStream()))
            val task = pool.submit {
                assertThrows(java.io.IOException::class.java) {
                    cn.liuguang.cinema.data.TvPushPayload.read(body,request,server.token)
                }
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertEquals(503,post(json("阻塞")))
            finish.countDown()
            task.get(2,TimeUnit.SECONDS)
            assertEquals(200,post(json("释放")))
            assertEquals("释放",received.single().content)
        } finally {
            finish.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3,TimeUnit.SECONDS)
        }
    }
}
