@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import cn.liuguang.cinema.data.Playback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Cold, independent URLs need a preflight before we leave a working source.
 * Read only the prefix for a file. Pass an entire small manifest to Media3 once
 * with the final redirect base. Always use the playback transport and headers. */
internal object StreamWarmup {
    suspend fun prepare(item: Playback, agent: String): Playback? = runInterruptible(Dispatchers.IO) {
        val uri = item.episode.url
        val bounds = okhttp3.Interceptor { chain ->
            chain.withConnectTimeout(3500,TimeUnit.MILLISECONDS).withReadTimeout(4500,TimeUnit.MILLISECONDS)
                .proceed(chain.request())
        }
        // Timeouts must be established before the connection, never in a
        // network interceptor after OkHttp has already picked its socket.
        val source = MediaNetwork.source(item,agent,probe=bounds).createDataSource()
        try {
            val spec = DataSpec.Builder().setUri(uri).setFlags(DataSpec.FLAG_ALLOW_GZIP).build()
            val length = source.open(spec)
            val bytes = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (bytes.size() < 512) {
                val n = source.read(chunk,0,chunk.size)
                if (n == C.RESULT_END_OF_INPUT) break
                if (n <= 0) return@runInterruptible null
                bytes.write(chunk,0,n)
            }
            val head = bytes.toByteArray()
            val mime = PreparedManifest.mime(head)
            if (mime == null) {
                val prefix = String(head,0,minOf(head.size,160),Charsets.UTF_8).trimStart().lowercase()
                if (head.size < 32 || prefix.startsWith("<") || prefix.startsWith("{") || prefix.startsWith("["))
                    return@runInterruptible null
                return@runInterruptible item
            }
            if (length > PreparedManifest.MAX_BYTES) return@runInterruptible null
            while (bytes.size() <= PreparedManifest.MAX_BYTES) {
                if (Thread.currentThread().isInterrupted) return@runInterruptible null
                val n = source.read(chunk,0,chunk.size)
                if (n == C.RESULT_END_OF_INPUT) {
                    if (length >= 0 && bytes.size().toLong() != length) return@runInterruptible null
                    return@runInterruptible item.copy(manifest=PreparedManifest(uri,mime,bytes.toByteArray(),source.uri?.toString() ?: uri))
                }
                if (n <= 0) return@runInterruptible null
                bytes.write(chunk,0,n)
            }
            null
        } finally { runCatching { source.close() } }
    }
}
