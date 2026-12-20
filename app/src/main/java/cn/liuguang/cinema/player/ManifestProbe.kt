package cn.liuguang.cinema.player

import androidx.media3.common.PlaybackException
import cn.liuguang.cinema.data.Catalog
import cn.liuguang.cinema.data.Playback
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/** A radio can accept the connection but never start its audio. Apply a
 * shorter read timeout to the first byte only. Okio leaves it in the same
 * buffer for Media3. Only the player's normal retry policy can reopen a URL. */
internal object IcyStream {
    fun matches(result: Response): Boolean {
        if (result.code != 200 || result.header("Content-Range") != null) return false
        val body = result.body ?: return false
        if (body.contentLength() >= 0L || body.contentType()?.type != "audio") return false
        return result.header("icy-metaint") != null || result.header("icy-br") != null ||
            !result.header("icy-name").isNullOrBlank()
    }

    fun awaitAudio(result: Response, firstByteMs: Long = 6_000L) {
        val stream = requireNotNull(result.body).source()
        val timeout = stream.timeout()
        val original = timeout.timeoutNanos()
        val limit = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(firstByteMs)
        val shorten = original == 0L || original > limit
        if (shorten) timeout.timeout(limit,java.util.concurrent.TimeUnit.NANOSECONDS)
        try {
            if (!stream.request(1)) throw java.io.EOFException("电台没有返回音频")
        } catch (error: java.io.IOException) {
            result.close()
            throw error
        } finally {
            if (shorten) timeout.timeout(original,java.util.concurrent.TimeUnit.NANOSECONDS)
        }
    }
}

/**
 * Observe the response already requested by the progressive extractor. No HEAD,
 * second signed GET, persistent URL cache or unrestricted network client. An
 * unrecognized container can be reopened as HLS/DASH exactly once on this item.
 */
internal class ManifestProbe private constructor(
    private val address: String,private val root: HttpUrl,
    private val documents: DocumentSession? = null,private val replayManifest: Boolean = true
) : Interceptor {
    private val response = AtomicReference<PreparedManifest?>()
    val captured get() = response.get() != null
    // ICY metadata identifies a live stream even when the catalog calls it
    // a normal .mp3 file. Never retain its moving prefix or try a manifest replay.
    @Volatile var radio = false
        private set
    val transientBody get() = radio || captured

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val result = chain.proceed(req)
        if (req.url != root || req.method != "GET") return result
        if (IcyStream.matches(result)) {
            radio = true
            // Prefix prefetch requests a bounded range. Its caller cancels
            // immediately on transientBody without waiting for station audio.
            if (req.header("Range") == null) IcyStream.awaitAudio(result)
            return result
        }
        if (response.get() != null || radio ||
            req.header("Range")?.startsWith("bytes=0-",true) == false) return result
        var entire = true
        if (result.code == 206) {
            val range = try { CloudByteRange.from(result) } catch (_: java.io.IOException) { return result }
            if (range.first != 0L) return result
            entire = range.length == range.total
        } else if (result.code != 200 || result.header("Content-Range") != null) return result
        val length = result.body?.contentLength() ?: return result
        if (length == 0L || documents == null && (!entire || length > PreparedManifest.MAX_BYTES)) return result
        // Normal media needs only the prefix. A document sample is bounded
        // separately and only a full playlist can seed a replay.
        try {
            val prefix = result.peekBody(512).bytes()
            val mime = PreparedManifest.mime(prefix)
            if (mime == null) {
                documents?.inspect(result,prefix,root)
                return result
            }
            if (!replayManifest || !entire || length > PreparedManifest.MAX_BYTES) return result
            val body = result.peekBody(PreparedManifest.MAX_BYTES + 1L).bytes()
            if (body.size <= PreparedManifest.MAX_BYTES && (length < 0 || length == body.size.toLong())) {
                response.compareAndSet(null,PreparedManifest(address,mime,body,result.request.url.toString()))
            }
        } catch (error: java.io.IOException) {
            result.close()
            throw error
        }
        return result
    }

    fun take(url: String,error: Int): PreparedManifest? {
        if (url != address || error != PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) return null
        return response.getAndSet(null)
    }

    fun takePage(item: Playback): Playback? = documents?.takePage(item)

    companion object {
        fun forItem(item: Playback,owner: Catalog? = null): ManifestProbe? {
            if (item.cast != null || item.cacheId.isNotBlank() || item.manifestMime() != null ||
                item.audioStream.isNotBlank() || item.discImage) return null
            val address = item.episode.url
            val documents = owner?.let { DocumentSession.create(item,it) } ?: return forUrl(address)
            val root = address.toHttpUrlOrNull() ?: return null
            return ManifestProbe(address,root,documents,canReplay(root))
        }

        fun forUrl(address: String): ManifestProbe? {
            val root = address.toHttpUrlOrNull() ?: return null
            if (!canReplay(root)) return null
            return ManifestProbe(address,root)
        }
        private fun canReplay(root: HttpUrl) = !root.encodedPath.lowercase().let {
            it.endsWith(".m3u8") || it.endsWith(".mpd") || it.endsWith(".ism")
        }
    }
}
