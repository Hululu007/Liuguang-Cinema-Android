package cn.liuguang.cinema.link

import kotlinx.coroutines.*
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Android's TLS provider requires a TCP socket. Make a temporary connected pair for the provider,
 * reject a different endpoint and close the listener before moving any bytes. Both pumps see
 * encrypted TLS records only. Closing either side unblocks the other, including a stuck write.
 */
internal object TlsTunnel {
    private fun pair(client: Socket): Socket {
        val local = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, local).use { listener ->
            listener.soTimeout = 2000
            client.connect(listener.localSocketAddress, 2000)
            val bridge = listener.accept()
            if (client.localSocketAddress != bridge.remoteSocketAddress || client.remoteSocketAddress != bridge.localSocketAddress) {
                bridge.close()
                throw IOException("回环端点不匹配")
            }
            bridge.tcpNoDelay = true
            return bridge
        }
    }

    suspend fun over(client: Socket, input: InputStream, output: OutputStream, link: Closeable, exchange: suspend () -> Unit) =
        withContext(Dispatchers.IO) {
            val bridge = pair(client)
            val ended = java.util.concurrent.atomic.AtomicBoolean()
            fun finish() {
                if (!ended.compareAndSet(false, true)) return
                runCatching { client.close() }
                runCatching { bridge.close() }
                runCatching { link.close() }
            }
            fun pump(from: InputStream, to: OutputStream, packet: Int) = launch {
                try {
                    val bytes = ByteArray(packet)
                    while (isActive) {
                        val length = from.read(bytes)
                        if (length < 0) break
                        if (length > 0) { to.write(bytes,0,length); to.flush() }
                    }
                } catch (_: IOException) {
                    // Let the authenticated channel report the transport error.
                } finally { finish() }
            }

            val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { finish() }
            }
            try {
                pump(bridge.getInputStream(),output,4096)
                pump(input,bridge.getOutputStream(),16*1024)
                exchange()
            } finally {
                cancel.cancel()
                finish()
            }
        }
}
