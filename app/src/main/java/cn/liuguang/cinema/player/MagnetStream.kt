@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.libtorrent4j.*
import org.libtorrent4j.swig.settings_pack
import java.io.*
import java.util.UUID

/** A confirmed magnet owns one session and one private, disposable directory.
 * Only pieces already verified by libtorrent can reach the decoder. */
object MagnetStream {
    private val lock = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var live: Stream? = null
    private val media = Regex("""(?i)\.(mp4|mkv|webm|avi|mov|m4a|mp3|ogg|opus|flac|ts|m4v|wav|aac)$""")
    fun parse(raw: String): String {
        if (!raw.trim().startsWith("magnet:?", true) || raw.length > 8192) throw UserProblem("请输入有效的磁力链接")
        val uri = ("https://local.invalid/?" + raw.trim().substringAfter('?')).toUri()
        val id = uri.getQueryParameters("xt").firstOrNull { Regex("""(?i)urn:btih:([0-9a-f]{40}|[a-z2-7]{32})""").matches(it) }
            ?: throw UserProblem("需要包含 BTIH 标识的磁力链接")
        // Resolve peers by DHT. Do not contact URLs, peers or web seeds supplied by the link.
        return "magnet:?xt=" + id
    }
    suspend fun open(context: Context, raw: String): Playback = withContext(Dispatchers.IO) {
        val magnet = parse(raw)
        lock.withLock {
            live?.let { live = null; it.stop() }
            val directory = File(context.cacheDir, "p2p-" + UUID.randomUUID())
            if (!directory.mkdir()) throw UserProblem("无法创建临时缓存")
            val manager = try { SessionManager() }
                catch (_: LinkageError) { directory.delete(); throw UserProblem("设备不支持此磁力播放组件") }
            var published = false
            try {
                val settings = SettingsPack()
                    .setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
                    .setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
                    .setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
                    .setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(), true)
                settings.setEnableDht(true)
                manager.start(SessionParams(settings))
                val hash = AddTorrentParams.parseMagnetUri(magnet).infoHashes.best
                manager.download(magnet, directory, TorrentFlags.DEFAULT_DONT_DOWNLOAD.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD))
                val end = SystemClock.elapsedRealtime() + 80000
                var info: TorrentInfo? = null
                var handle: TorrentHandle? = null
                while (info == null && SystemClock.elapsedRealtime() < end) {
                    delay(400)
                    handle = manager.find(hash)
                    if (handle != null && handle.isValid) info = handle.torrentFile()?.takeIf { it.isValid }
                }
                val meta = info ?: throw UserProblem("没有收到资源信息，可能没有在线节点")
                val torrent = handle ?: throw UserProblem("节点已断开")
                val files = meta.files()
                if (files.numFiles() !in 1..10000) throw UserProblem("资源文件数超出限制")
                val candidates = (0 until files.numFiles()).filter { i ->
                    val file = File(directory, files.filePath(i)).canonicalFile
                    if (!file.toPath().startsWith(directory.canonicalFile.toPath()) ||
                        files.fileFlags(i).and_(FileStorage.FLAG_SYMLINK).to_int() != 0) throw UserProblem("资源包含异常路径或符号链接")
                    !files.padFileAt(i) && media.containsMatchIn(files.fileName(i))
                }
                val index = candidates.maxByOrNull { files.fileSize(it) } ?: throw UserProblem("未找到可播放的音视频文件")
                val size = files.fileSize(index)
                if (size <= 0 || size > directory.usableSpace - 256L * 1024 * 1024) throw UserProblem("本机剩余空间不足以缓存所选媒体")
                val priority = Array(files.numFiles()) { if (it == index) Priority.DEFAULT else Priority.IGNORE }
                torrent.prioritizeFiles(priority)
                val file = File(directory, files.filePath(index)).canonicalFile
                val stream = Stream(manager, torrent, directory, file, files.fileOffset(index), size, meta.pieceLength())
                currentCoroutineContext().ensureActive()
                live = stream
                published = true
                val name = files.fileName(index)
                val item = singleFilm(name, "lgstream://media/" + directory.name, "ephemeral:magnet", id = directory.name)
                Playback(item, audio = name.substringAfterLast('.').lowercase() in setOf("mp3","m4a","flac","ogg","aac","opus","wav"))
            } catch (_: LinkageError) { throw UserProblem("当前系统不支持磁力播放") }
            finally {
                if (!published) {
                    runCatching { manager.stop() }
                    erase(directory)
                }
            }
        }
    }
    fun close(id: String) {
        cleanup.launch {
            lock.withLock {
                val stream = live ?: return@withLock
                if (stream.directory.name == id) {
                    live = null
                    stream.stop()
                }
            }
        }
    }
    private fun erase(root: File) {
        if (!root.name.matches(Regex("p2p-[0-9a-f-]{36}")) || root.canonicalFile != root.absoluteFile) return
        fun drop(file: File) {
            if (!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isDirectory) file.listFiles()?.forEach(::drop)
            file.delete()
        }
        drop(root)
    }
    fun clearStale(context: Context) {
        cleanup.launch { lock.withLock {
            context.cacheDir.listFiles()?.filter { it.name.startsWith("p2p-") && it != live?.directory }?.forEach { runCatching { erase(it) } }
        } }
    }
    fun source(id: String) = DataSource.Factory { Reader(id) }
    private class Stream(val manager: SessionManager, val torrent: TorrentHandle, val directory: File,
                         val file: File, val offset: Long, val length: Long, val piece: Int) {
        private var closed = false
        @Synchronized fun stop() {
            closed = true
            try { manager.stop() } finally { erase(directory) }
        }
        @Synchronized fun ready(index: Int, urgent: Boolean): Boolean {
            if (closed || !torrent.isValid) throw IOException("Stream closed")
            if (torrent.havePiece(index)) return true
            if (urgent) torrent.setPieceDeadline(index, 0)
            return false
        }
    }
    private class Reader(private val id: String) : BaseDataSource(true) {
        private var stream: Stream? = null
        private var file: RandomAccessFile? = null
        private var uri: Uri? = null
        private var position = 0L
        private var remaining = 0L
        override fun getUri() = uri
        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val item = live?.takeIf { it.directory.name == id } ?: throw IOException("No active stream")
            position = dataSpec.position
            if (position > item.length) throw EOFException()
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) item.length - position else minOf(item.length - position, dataSpec.length)
            uri = dataSpec.uri
            stream = item
            transferStarted(dataSpec)
            return remaining
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val input = stream ?: throw IOException("Stream closed")
            val cursor = input.offset + position
            val piece = (cursor / input.piece).toInt()
            val cap = minOf(length.toLong(), remaining, input.piece - cursor % input.piece).toInt()
            val until = SystemClock.elapsedRealtime() + 30000
            var urgent = true
            while (!input.ready(piece, urgent) || !input.file.exists() || input.file.length() < position + cap) {
                urgent = false
                if (SystemClock.elapsedRealtime() > until) throw IOException("Piece timeout")
                try { Thread.sleep(75) } catch (_: InterruptedException) { throw InterruptedIOException() }
            }
            val reader = file ?: RandomAccessFile(input.file, "r").also { file = it }
            reader.seek(position)
            reader.readFully(buffer, offset, cap)
            position += cap
            remaining -= cap
            bytesTransferred(cap)
            return cap
        }
        override fun close() {
            try { file?.close() } finally {
                file = null; uri = null
                if (stream != null) { stream = null; transferEnded() }
            }
        }
    }
}
