@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import cn.liuguang.cinema.BuildConfig
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.net.toUri
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

object MediaExtras {
    data class Song(val cover: ByteArray? = null, val title: String = "", val artist: String = "")
    private class Preview(val ranged: IjkInput?) {
        fun cancel() { runCatching { ranged?.close() } }
    }
    private val previewTicket = AtomicLong()
    private val activePreview = AtomicReference<Preview?>(null)
    suspend fun song(context: Context, item: Playback): Song = withContext(Dispatchers.IO) {
        if (!item.episode.url.startsWith("content:") && !item.episode.url.startsWith("file:")) return@withContext Song()
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(context, item.episode.url.toUri())
            Song(reader.embeddedPicture?.takeIf { it.size < 8_000_000 },
                reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty(),
                reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty())
        } catch (_: Exception) { Song() } finally { runCatching { reader.release() } }
    }
    /** Latest preview wins. A stale extraction is cancelled instead of blocking
     * later requests behind a global mutex; obsolete results are never installed. */
    suspend fun preview(context: Context, item: Playback, position: Long, network: Boolean): Bitmap? {
        if (item.audio || item.live || item.discImage || item.cacheId.isNotBlank()) return null
        val url = item.episode.url
        if (url.web() && (!network || !item.headers.isEmpty() ||
                !Regex("""(?i)\.(mp4|mkv|webm|mov)(\?|$)""").containsMatchIn(url))) return null
        if (!(url.web() || url.startsWith("file:") || url.startsWith("content:"))) return null
        val ticket = previewTicket.incrementAndGet()
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val reader = MediaMetadataRetriever()
            val ranged = if (url.web() && (item.publicOnly || item.cast != null)) IjkInput(MediaNetwork.source(item),url.toUri()) else null
            val handle = Preview(ranged)
            activePreview.getAndSet(handle)?.cancel()
            val job = currentCoroutineContext()[Job]
            val cancellation = job?.invokeOnCompletion { cause ->
                if (cause != null) handle.cancel()
            }
            try {
                if (ticket != previewTicket.get()) return@withContext null
                if (ranged != null) reader.setDataSource(ranged as android.media.MediaDataSource)
                else if (url.web()) reader.setDataSource(url, emptyMap())
                else reader.setDataSource(context, url.toUri())
                currentCoroutineContext().ensureActive()
                val time = position.coerceAtLeast(0L) * 1000
                val frame = if (android.os.Build.VERSION.SDK_INT >= 27)
                    reader.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 360, 203)
                else reader.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                currentCoroutineContext().ensureActive()
                if (ticket == previewTicket.get()) frame else null
            } catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { null }
            finally {
                cancellation?.dispose()
                activePreview.compareAndSet(handle,null)
                runCatching { reader.release() }
                runCatching { ranged?.close() }
            }
        }
    }
    suspend fun readText(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val data = context.contentResolver.openInputStream(uri)?.use { it.bounded(5_242_880) }
            ?: throw UserProblem("无法读取文件，请重新选择")
        CaptionFiles.decode(data)
    }
    suspend fun matchLyrics(title: String, artist: String): String {
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", title.substringBeforeLast('.'))
            .apply { if (artist.isNotBlank()) addQueryParameter("artist_name", artist) }.build()
        val raw = org.json.JSONArray(Net.read(url.toString(), mapOf("User-Agent" to "LiuguangCinema/${BuildConfig.VERSION_NAME} (https://github.com/binchen6/Liuguang-Cinema-Android)"), publicOnly = true).text())
        return raw.objects().firstOrNull { it.text("syncedLyrics").isNotBlank() }?.text("syncedLyrics")
            ?: throw UserProblem("没有匹配的逐行歌词，请尝试导入 LRC 文件")
    }
}
