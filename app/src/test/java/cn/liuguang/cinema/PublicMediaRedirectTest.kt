package cn.liuguang.cinema

import cn.liuguang.cinema.player.MediaNetwork
import okhttp3.Dns
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Two loopback servers, one test CA, no real DNS or remote requests. */
class PublicMediaRedirectTest {
    private fun exercise(action: (MockWebServer,MockWebServer,okhttp3.OkHttpClient)->Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("video.example").build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { plain ->
            MockWebServer().use { secure ->
                secure.useHttps(server.sslSocketFactory(),false)
                val address = InetAddress.getByName("127.0.0.1")
                plain.start(address,0)
                secure.start(address,0)
                val client = MediaNetwork.publicTransport.newBuilder()
                    .sslSocketFactory(trust.sslSocketFactory(),trust.trustManager)
                    .dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> {
                            check(hostname=="video.example")
                            return listOf(address)
                        }
                    }).callTimeout(5,TimeUnit.SECONDS).build()
                try { action(plain,secure,client) }
                finally { client.connectionPool.evictAll() }
            }
        }
    }

    @Test fun cleartextPlaylistMayUpgradeToSecureSegments() = exercise { plain,secure,client ->
        plain.enqueue(MockResponse().setResponseCode(302)
            .setHeader("Location","https://video.example:${secure.port}/part.ts"))
        secure.enqueue(MockResponse().setResponseCode(206).setBody("part"))
        val request = Request.Builder().url("http://video.example:${plain.port}/part.ts")
            .header("Range","bytes=4-7").build()
        client.newCall(request).execute().use {
            assertEquals(206,it.code)
            assertTrue(it.request.url.isHttps)
            assertEquals("part",it.body?.string())
        }
        assertEquals("bytes=4-7",secure.takeRequest(1,TimeUnit.SECONDS)?.getHeader("Range"))
    }

    @Test fun redirectCannotLoseTlsOrLeavePublicScope() = exercise { plain,secure,client ->
        for (to in listOf("http://video.example:${plain.port}/part.ts",
            "https://127.0.0.1:${plain.port}/part.ts","https://guest@video.example:${secure.port}/part.ts")) {
            secure.enqueue(MockResponse().setResponseCode(302).setHeader("Location",to))
            val request = Request.Builder().url("https://video.example:${secure.port}/start").build()
            val refused = assertThrows(IOException::class.java) {
                client.newCall(request).execute().close()
            }
            assertEquals("媒体重定向目标无效",refused.message)
            assertEquals(0,plain.requestCount)
        }
        assertEquals(3,secure.requestCount)
    }
}
