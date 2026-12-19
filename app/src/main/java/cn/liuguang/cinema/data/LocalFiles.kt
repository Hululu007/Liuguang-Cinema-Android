package cn.liuguang.cinema.data

import android.content.ContentResolver
import cn.liuguang.cinema.player.CaptionFiles
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import androidx.core.net.toUri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

object LocalFiles {
    private val images = setOf("png","jpg","jpeg","webp")
    private val texts = setOf("srt","ass","ssa","vtt","lrc")
    private val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    private data class Entry(val uri: String, val name: String, val mime: String) {
        val extension = name.substringAfterLast('.', "").lowercase()
        val base = name.substringBeforeLast('.').lowercase()
        val kind get() = ExternalTitle.kind(extension, mime)
    }
    fun remember(resolver: ContentResolver, uri: Uri): Boolean = runCatching {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.isSuccess
    fun forget(resolver: ContentResolver, uri: String) {
        runCatching { resolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
    private fun displayName(resolver: ContentResolver, uri: Uri, signal: CancellationSignal? = null): String? =
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        } catch (e: CancellationException) { throw e }
        catch (_: RuntimeException) { null }

    // Providers may be remote or ignore cancellation. Limit concurrent lookups and never
    // wait for their I/O on the main thread, even when the next file replaces this one.
    private val nameQueries = Dispatchers.IO.limitedParallelism(2).asExecutor()
    internal suspend fun external(resolver: ContentResolver, uri: Uri, mime: String?): Playback {
        require(uri.scheme == "content")
        val name = withTimeoutOrNull(800L) {
            suspendCancellableCoroutine<String?> { reply ->
                val signal = CancellationSignal()
                reply.invokeOnCancellation { Dispatchers.IO.asExecutor().execute { signal.cancel() } }
                nameQueries.execute {
                    if (reply.isActive) {
                        val value = runCatching { displayName(resolver, uri, signal) }
                        reply.resumeWith(value)
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        return ExternalTitle.playback(name, uri.lastPathSegment, uri.toString(), mime)
    }

    private fun entry(resolver: ContentResolver, uri: Uri): Entry {
        val name = displayName(resolver, uri)?.takeIf { it.isNotBlank() } ?: "本地媒体"
        return Entry(uri.toString(), name, resolver.getType(uri).orEmpty())
    }
    suspend fun selected(resolver: ContentResolver, uris: List<Uri>): List<Film> = withContext(Dispatchers.IO) {
        films(uris.filter { it.scheme == "content" }.distinct().take(1000).mapNotNull {
            ensureActive()
            try { entry(resolver,it) } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }
        })
    }
    private fun films(rows: List<Entry>): List<Film> {
        val pictures = rows.filter { it.extension in images }.associateBy { it.base }
        val lyrics = rows.filter { it.extension == "lrc" }.associateBy { it.base }
        val videos=rows.filter { it.kind.isNotEmpty() }
        val names=videos.groupingBy { it.base.trim() }.eachCount()
        val subtitles=mutableMapOf<String,MutableList<Entry>>()
        rows.forEach { entry ->
            if (entry.extension in texts) CaptionFiles.stems(entry.name).forEach { stem ->
                if (names[stem]==1) subtitles.getOrPut(stem) { mutableListOf() }.add(entry)
            }
        }
        return videos.map { media ->
            val nearby=subtitles[media.base.trim()].orEmpty()
            val tracks=CaptionFiles.siblings(media.name,nearby,Entry::name,Entry::uri)
            val art = pictures[media.base] ?: pictures["cover"] ?: pictures["folder"]
            Film("local", media.uri, media.name.substringBeforeLast('.'), art?.uri.orEmpty(), remark = media.kind,
                lyrics = lyrics[media.base]?.uri.orEmpty(), sidecar = tracks.firstOrNull()?.uri.orEmpty(),
                localSubtitles=tracks.associate { it.name to it.uri })
        }
    }
    suspend fun scan(resolver: ContentResolver, tree: Uri): List<Film> = withContext(Dispatchers.IO) {
        val queue = ArrayDeque<String>()
        queue.add(DocumentsContract.getTreeDocumentId(tree))
        val visited = mutableSetOf<String>()
        val found = mutableListOf<Film>()
        var scanned = 0
        while (queue.isNotEmpty()) {
            ensureActive()
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val rows = mutableListOf<Entry>()
            resolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    ensureActive()
                    if (++scanned > 20000 || found.size > 6000) throw UserProblem("文件夹过大，请选择更具体的子目录")
                    val child = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2).orEmpty()
                    if (mime == Document.MIME_TYPE_DIR) queue.add(child)
                    else rows.add(Entry(DocumentsContract.buildDocumentUriUsingTree(tree, child).toString(), name, mime))
                }
            } ?: throw UserProblem("无法读取文件夹，请重新授权")
            found.addAll(films(rows))
        }
        found.distinctBy { it.identity }.sortedBy { it.name.lowercase() }
    }
    fun retain(store: Vault, key: String, files: List<Film>) {
        val saved = files.distinctBy { it.identity }
        store.put(key, JSONArray(saved.map { it.bookmark() }))
    }
}
