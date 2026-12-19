@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import cn.liuguang.cinema.data.Playback
import java.util.concurrent.atomic.AtomicReference

/** A catalog or a signed CDN endpoint can return a playlist with no file extension.
 * Feed the actual first response to the manifest parser once. Never persist it
 * to a media entry, replay it after changing URL, or intercept segment loads. */
class PreparedManifest internal constructor(
    private val address: String, val mime: String, bytes: ByteArray,
    internal val responseAddress: String? = null,
    private val clock: () -> Long = { System.nanoTime()/1_000_000 }
) {
    private val data = AtomicReference<ByteArray?>(bytes)
    private val expires = clock()+10_000L
    internal fun matches(url: String) = address == url
    internal fun consume(url: String): ByteArray? {
        if (!matches(url)) return null
        val first = data.getAndSet(null)
        return first?.takeIf { clock() < expires }
    }

    internal fun wrap(network: DataSource.Factory) = DataSource.Factory {
        object : DataSource {
            private val listeners = mutableListOf<TransferListener>()
            private var current: DataSource? = null
            override fun addTransferListener(transferListener: TransferListener) {
                listeners.add(transferListener)
                current?.addTransferListener(transferListener)
            }
            override fun open(dataSpec: DataSpec): Long {
                val bytes = if (dataSpec.position == 0L && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET)
                    consume(dataSpec.uri.toString()) else null
                val source = if (bytes == null) network.createDataSource() else ByteArrayDataSource(bytes)
                current = source
                listeners.forEach(source::addTransferListener)
                // Use the final URL of a redirect as the base for relative segment URIs.
                val spec = if (bytes != null && responseAddress != null)
                    dataSpec.withUri(Uri.parse(responseAddress)) else dataSpec
                return source.open(spec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(current).read(buffer,offset,length)
            override fun getUri(): Uri? = current?.uri
            override fun getResponseHeaders() = current?.responseHeaders.orEmpty()
            override fun close() { try { current?.close() } finally { current=null } }
        }
    }
    internal companion object {
        private val dash = Regex("""^(?:<\?xml[^>]*>\s*)?<MPD(?:\s|>)""")
        const val MAX_BYTES = 2_097_152
        fun mime(body: ByteArray): String? {
            if (body.size !in 7..MAX_BYTES) return null
            val head = String(body,0,minOf(body.size,512),Charsets.UTF_8).trimStart('\uFEFF','\r','\n',' ','\t')
            return when {
                head.startsWith("#EXTM3U") -> MimeTypes.APPLICATION_M3U8
                dash.containsMatchIn(head) -> MimeTypes.APPLICATION_MPD
                else -> null
            }
        }
        fun detect(url: String,body: ByteArray): PreparedManifest? {
            return mime(body)?.let { PreparedManifest(url,it,body) }
        }
    }
}
internal fun Playback.manifestMime(url: String = episode.url): String? = manifest?.takeIf { it.matches(url) }?.mime
