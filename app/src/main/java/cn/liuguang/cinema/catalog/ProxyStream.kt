package cn.liuguang.cinema.catalog

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Job

/** Finite segments still go through DirectoryProxyFrame. An open FLV stream
 * must be identified from the bytes, not just a type supplied by a site. */
internal object LiveFlv {
    const val HEADER = 9
    const val MIME = "video/x-flv"
    fun valid(bytes: ByteArray): Boolean =
        bytes.size == HEADER && bytes[0] == 70.toByte() && bytes[1] == 76.toByte() &&
            bytes[2] == 86.toByte() && bytes[3] == 1.toByte() &&
            bytes[4].toInt() in setOf(1,4,5) && bytes[5].toInt() == 0 && bytes[6].toInt() == 0 &&
            bytes[7].toInt() == 0 && bytes[8].toInt() == HEADER

    /** Consume exactly the validated prefix, or rewind even a short read. */
    fun header(input: BufferedInputStream, status: Int, type: String): ByteArray? {
        if (status != 200 || type.substringBefore(';').trim().lowercase() !in
            setOf(MIME,"video/flv","application/octet-stream","application/x-flv")) return null
        input.mark(HEADER)
        val prefix = ByteArray(HEADER)
        var size = 0
        while (size < HEADER) {
            val n = input.read(prefix,size,HEADER-size)
            if (n <= 0) break
            size += n
            if (prefix[0] != 70.toByte()) break
        }
        if (size == HEADER && valid(prefix)) return prefix
        input.reset()
        return null
    }
}

/** One HTTP reader, one optional native live body. This context is never
 * serialized. Only a local verified proxy request can attach a pipe to it. */
internal class ProxyStream(private val abort: () -> Unit) :
    AbstractCoroutineContextElement(Key), Closeable {
    companion object Key : CoroutineContext.Key<ProxyStream>
    val lease = Job()
    private var copy: (suspend (OutputStream) -> Unit)? = null
    private var dispose: (() -> Unit)? = null
    val attached: Boolean @Synchronized get() = copy != null

    init {
        lease.invokeOnCompletion { failure ->
            val release = synchronized(this) {
                copy = null
                dispose.also { dispose = null }
            }
            try { release?.invoke() } finally { if (failure != null) abort() }
        }
    }

    @Synchronized fun attach(close: () -> Unit, read: suspend (OutputStream) -> Unit): Boolean {
        if (!lease.isActive || copy != null) return false
        dispose = close
        copy = read
        return true
    }

    @Volatile private var progress = System.nanoTime()
    fun flowing() = attached && System.nanoTime() - progress < 60_000_000_000L

    suspend fun transfer(output: OutputStream) {
        val send = synchronized(this) { copy } ?: throw IOException("Live source closed")
        send(object : OutputStream() {
            override fun write(b: Int) { output.write(b); progress = System.nanoTime() }
            override fun write(bytes: ByteArray,offset: Int,count: Int) {
                output.write(bytes,offset,count)
                progress = System.nanoTime()
            }
        })
    }

    override fun close() { lease.complete() }
}
