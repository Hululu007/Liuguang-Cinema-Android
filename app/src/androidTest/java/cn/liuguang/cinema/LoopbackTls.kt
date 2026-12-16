package cn.liuguang.cinema

import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.Closeable
import java.io.IOException
import java.net.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** In-process, self-signed endpoint. No certificate or keys leave this fixture.
 * Check both direct HTTPS and an HTTP playlist following a segment onto HTTPS. */
internal class LoopbackTls : Closeable {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val leaf = HeldCertificate.Builder().commonName("localhost")
        .addSubjectAlternativeName("127.0.0.1").build()
    private val certs = HandshakeCertificates.Builder().heldCertificate(leaf).build()
    private val tls = certs.sslContext().serverSocketFactory.createServerSocket(0,8,loopback) as SSLServerSocket
    private val plain = ServerSocket(0,8,loopback)
    private val workers = Executors.newFixedThreadPool(2)
    val attempts = AtomicInteger()
    val negotiated = AtomicInteger()
    val playlists = AtomicInteger()
    val direct get() = "https://127.0.0.1:${tls.localPort}/private.m3u8"
    val nested get() = "http://127.0.0.1:${plain.localPort}/public.m3u8"

    init {
        workers.execute {
            while(!tls.isClosed) try {
                tls.accept().use { client ->
                    attempts.incrementAndGet()
                    client.soTimeout = 2000
                    (client as SSLSocket).startHandshake()
                    negotiated.incrementAndGet()
                    client.getInputStream().read()
                }
            } catch (_: IOException) { /* expected certificate rejection or shutdown */ }
        }
        workers.execute {
            while(!plain.isClosed) try {
                plain.accept().use { client ->
                    client.soTimeout = 2000
                    val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    val body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nhttps://127.0.0.1:${tls.localPort}/clip.ts\n#EXT-X-ENDLIST\n"
                    val reply = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    client.getOutputStream().write(reply.toByteArray(Charsets.US_ASCII))
                    playlists.incrementAndGet()
                }
            } catch (_: IOException) { /* connection discarded or server closed */ }
        }
    }

    fun controlHandshake() {
        // Only this test client is explicitly pinned to the single test leaf.
        val client = HandshakeCertificates.Builder().addTrustedCertificate(leaf.certificate).build()
        (client.sslSocketFactory().createSocket(loopback,tls.localPort) as SSLSocket).use {
            it.soTimeout = 3000
            it.startHandshake()
            it.getOutputStream().write(1)
        }
    }

    override fun close() {
        plain.close()
        tls.close()
        workers.shutdownNow()
    }
}
