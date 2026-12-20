package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectorySubmission
import cn.liuguang.cinema.catalog.ScriptSandbox
import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.singleTransmission
import java.io.IOException
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class DirectoryTransmissionTest {
    private fun server() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"),0) }

    @Test fun onlyGesturesAndCommandsSuppressDirectoryStartupRetry() {
        assertTrue(DirectorySubmission.once("action",false))
        assertTrue(DirectorySubmission.once("action",true))
        assertTrue(DirectorySubmission.once("detail",true))
        assertFalse(DirectorySubmission.once("detail",false))
        assertFalse(DirectorySubmission.once("home",true))
        assertFalse(DirectorySubmission.once("search",false))
    }

    @Test fun writesDoNotResubmitOnServerRetryOrMethodPreservingRedirect() = runBlocking {
        for (method in listOf("POST","PUT","PATCH","DELETE")) {
            for (status in listOf(307,308,503)) server().use { origin ->
                val response = MockResponse().setResponseCode(status).setBody("first")
                if (status == 503) response.setHeader("Retry-After","0")
                else response.setHeader("Location","/second")
                origin.enqueue(response)
                origin.enqueue(MockResponse().setBody("replayed"))
                val result = Net.exchange(origin.url("/submit").toString(),method,body="one".toByteArray())
                assertEquals(status,result.code)
                assertEquals("first",result.text())
                assertEquals(1,origin.requestCount)
                val request = origin.takeRequest()
                assertEquals(method,request.method)
                assertEquals("one",request.body.readUtf8())
            }
        }
    }

    @Test fun commandReadsAlsoCannotRetryButASeparateCallCanReuseItsRequest() {
        val client = OkHttpClient.Builder().singleTransmission().build()
        server().use { origin ->
            val request = Request.Builder().url(origin.url("/once")).build()
            origin.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After","0"))
            origin.enqueue(MockResponse().setBody("new call"))
            try {
                client.newCall(request).execute().use { assertEquals(503,it.code) }
            } catch (e: IOException) {
                // A bodyless 503 may reach the network guard before OkHttp returns it.
                assertTrue(e.message.orEmpty().contains("已停止重复提交"))
            }
            assertEquals(1,origin.requestCount)
            client.newCall(request).execute().use { assertEquals("new call",it.body!!.string()) }
            assertEquals(2,origin.requestCount)
        }
    }

    @Test fun optionalRedirectToAReceiptDoesNotForwardFormOrPrivateHeaders() = runBlocking {
        server().use { submit -> server().use { receipt ->
            submit.enqueue(MockResponse().setResponseCode(303).setHeader("Location",receipt.url("/ok")))
            receipt.enqueue(MockResponse().setBody("receipt"))
            val result = Net.exchange(submit.url("/submit").toString(),"POST",
                mapOf("Cookie" to "optional=sample","X-Site" to "sample"),"form".toByteArray())
            assertEquals("receipt",result.text())
            assertEquals(1,submit.requestCount)
            val next = receipt.takeRequest()
            assertEquals("GET",next.method)
            assertEquals(0L,next.bodySize)
            assertNull(next.getHeader("Cookie"))
            assertNull(next.getHeader("X-Site"))
        } }
    }

    @Test fun scriptBinaryProxyChecksTheTotalAndEveryPartBeforePublishing() = runBlocking {
        val original = ByteArray(2*1024*1024+7) { (it*17+it%97).toByte() }
        val encoded = java.util.Base64.getEncoder()
        var count = 0
        val result = ScriptSandbox.proxyBody(original.size) { offset,length ->
            count++
            assertEquals(0,offset%3)
            assertTrue(length in 1..384*1024)
            encoded.encodeToString(original.copyOfRange(offset,offset+length))
        }
        assertTrue(count>1)
        assertArrayEquals(original,result)
        for (size in listOf(-1,0,8*1024*1024+1)) {
            assertTrue(runCatching { ScriptSandbox.proxyBody(size) { _,_ -> error("read before validating") } }
                .exceptionOrNull() is UserProblem)
        }
        for (part in listOf("AA==","AABBCCDD","not!","")) {
            assertTrue(runCatching { ScriptSandbox.proxyBody(3) { _,_ -> part } }.exceptionOrNull() is UserProblem)
        }
    }
}
