package cn.liuguang.cinema.data

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

object LocalFiles {
    private val videos = setOf("avi","mkv","m4v","mov","mp4","webm","ts","m2ts","3gp","flv","mpeg","mpg","wmv")
    private val songs = setOf("aac","flac","ogg","opus","mp3","m4a","wav","amr","ape","oga")
    private val images = setOf("png","jpg","jpeg","webp")
    private val texts = setOf("srt","ass","ssa","vtt","lrc")
    private val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    private data class Entry(val uri: String, val name: String, val mime: String) {
        val extension = name.substringAfterLast('.', "").lowercase()
        val base = name.substringBeforeLast('.').lowercase()
        val kind get() = when {
            extension=="iso" || mime in setOf("application/x-iso9660-image","application/x-iso-image") -> "光盘镜像"
            extension in songs || mime.startsWith("audio/") -> "音乐"
            extension in videos || mime.startsWith("video/") -> "视频"
            else -> ""
        }
    }
    fun remember(resolver: ContentResolver, uri: Uri): Boolean = runCatching {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.isSuccess
    fun forget(resolver: ContentResolver, uri: String) {
        runCatching { resolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
    private fun entry(resolver: ContentResolver, uri: Uri): Entry {
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToNext()) it.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "本地媒体"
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
        val subtitles = rows.filter { it.extension in texts && it.extension != "lrc" }.associateBy { it.base }
        return rows.filter { it.kind.isNotEmpty() }.map { media ->
            val art = pictures[media.base] ?: pictures["cover"] ?: pictures["folder"]
            Film("local", media.uri, media.name.substringBeforeLast('.'), art?.uri.orEmpty(), remark = media.kind,
                lyrics = lyrics[media.base]?.uri.orEmpty(), sidecar = subtitles[media.base]?.uri.orEmpty())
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
