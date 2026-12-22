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
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID

/** A confirmed magnet owns one session and one private, disposable directory.
 * Only pieces already verified by libtorrent can reach the decoder. */
object MagnetStream {
    private val lock = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var live: Stream? = null
    // Kept alive until the replacement stream is actually adopted or the new
    // preparation is cancelled and rolled back.
    @Volatile private var previous: Stream? = null
    private val media = Regex(
        """(?i)\.(mp4|mkv|webm|avi|mov|m4v|ts|mts|m2ts|flv|f4v|wmv|asf|rmvb|rm|mpg|mpeg|vob|3gp|3g2|ogv|divx|m4a|mp3|ogg|opus|flac|wav|aac|ape|wma|alac|dsf|dff|mka)$"""
    )
    private val audioExt = setOf("mp3", "m4a", "flac", "ogg", "aac", "opus", "wav", "ape", "wma", "alac", "dsf", "dff", "mka")
    private const val DHT_ROUTERS =
        "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.aelitis.com:6881"

    fun decodeThunder(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("thunder://", true)) return trimmed
        val payload = trimmed.substring(10).trim()
        return runCatching {
            val decoded = String(Base64.getDecoder().decode(payload), Charsets.UTF_8)
            if (decoded.startsWith("AA") && decoded.endsWith("ZZ") && decoded.length > 4)
                decoded.substring(2, decoded.length - 2).trim()
            else decoded.trim()
        }.getOrDefault(trimmed)
    }

    fun isMagnet(raw: String): Boolean {
        val normalized = decodeThunder(raw).trim()
        return normalized.startsWith("magnet:?", true)
    }

    fun parse(raw: String): String {
        val normalized = decodeThunder(raw).trim()
        if (!normalized.startsWith("magnet:?", true) || normalized.length > 16384)
            throw UserProblem("请输入有效的磁力链接")
        val query = normalized.substringAfter('?')
        val params = query.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq).lowercase() to part.substring(eq + 1)
        }
        val id = params.firstOrNull { (k, v) ->
            k == "xt" && Regex("""(?i)urn:btih:([0-9a-f]{40}|[a-z2-7]{32})""").matches(
                runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            )
        }?.second?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?: throw UserProblem("需要包含 BTIH 标识的磁力链接")
        val out = StringBuilder("magnet:?xt=").append(id)
        val dn = params.firstOrNull { it.first == "dn" }?.second?.takeIf { it.isNotBlank() && it.length <= 512 }
        if (dn != null) out.append("&dn=").append(dn)
        val trackers = linkedSetOf<String>()
        for ((k, v) in params) {
            if (k != "tr" || trackers.size >= 24) continue
            val decoded = runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v).trim()
            if (decoded.length !in 8..512 || decoded.any(Char::isISOControl)) continue
            val allowed = when {
                decoded.startsWith("http://", true) || decoded.startsWith("https://", true) -> Net.isPublicEndpoint(decoded)
                decoded.startsWith("udp://", true) || decoded.startsWith("wss://", true) -> {
                    val host = decoded.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
                    host.isNotBlank() && host != "localhost" && !host.startsWith("127.") && !host.startsWith("10.") &&
                        !host.startsWith("192.168.") && !host.startsWith("169.254.")
                }
                else -> false
            }
            if (allowed) trackers += decoded
        }
        for (tr in trackers) {
            out.append("&tr=").append(URLEncoder.encode(tr, "UTF-8"))
        }
        return out.toString()
    }

    suspend fun open(
        context: Context,
        raw: String,
        preferredTitle: String = "",
        preferredPicture: String = ""
    ): Playback = withContext(Dispatchers.IO) {
        val magnet = parse(raw)
        var retired: List<Stream> = emptyList()
        val playback = lock.withLock {
            val directory = File(context.cacheDir, "p2p-" + UUID.randomUUID())
            if (!directory.mkdir()) throw UserProblem("无法创建临时缓存")
            val manager = try { SessionManager() }
                catch (_: LinkageError) { directory.delete(); throw UserProblem("设备不支持此磁力播放组件") }
            var published = false
            try {
                val settings = SettingsPack()
                    .setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
                    .setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
                    .setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
                    .setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(), true)
                    .setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), DHT_ROUTERS)
                settings.setEnableDht(true)
                manager.start(SessionParams(settings))
                val hash = AddTorrentParams.parseMagnetUri(magnet).infoHashes.best
                manager.download(magnet, directory, TorrentFlags.DEFAULT_DONT_DOWNLOAD.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD))
                val end = SystemClock.elapsedRealtime() + 80000
                var info: TorrentInfo? = null
                var handle: TorrentHandle? = null
                while (info == null && SystemClock.elapsedRealtime() < end) {
                    delay(350)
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
                    !files.padFileAt(i) && files.fileSize(i) > 0 && media.containsMatchIn(files.fileName(i))
                }.sortedWith(compareBy<Int> { files.filePath(it).lowercase() })
                if (candidates.isEmpty()) throw UserProblem("未找到可播放的音视频文件")
                val defaultFileIndex = candidates.maxByOrNull { files.fileSize(it) } ?: candidates.first()
                val defaultSize = files.fileSize(defaultFileIndex)
                if (defaultSize <= 0 || defaultSize > directory.usableSpace - 256L * 1024 * 1024)
                    throw UserProblem("本机剩余空间不足以缓存所选媒体")
                val entries = linkedMapOf<Int, FileEntry>()
                for (idx in candidates) {
                    entries[idx] = FileEntry(
                        index = idx,
                        file = File(directory, files.filePath(idx)).canonicalFile,
                        offset = files.fileOffset(idx),
                        length = files.fileSize(idx)
                    )
                }
                val stream = Stream(manager, torrent, directory, files.numFiles(), meta.pieceLength(), entries, defaultFileIndex)
                stream.focusFile(defaultFileIndex)
                currentCoroutineContext().ensureActive()
                val episodes = candidates.map { idx ->
                    Episode(files.fileName(idx), "lgstream://media/${directory.name}/$idx")
                }
                val startEpisodeIndex = candidates.indexOf(defaultFileIndex).coerceAtLeast(0)
                val title = preferredTitle.ifBlank {
                    meta.name()?.takeIf { it.isNotBlank() } ?: files.fileName(defaultFileIndex)
                }
                val film = Film(
                    id = directory.name,
                    site = "ephemeral:magnet",
                    name = title,
                    picture = preferredPicture,
                    remark = if (episodes.size > 1) "磁力 · ${episodes.size} 个文件" else "磁力播放",
                    lines = listOf(Line("磁力文件", episodes))
                )
                val ext = files.fileName(defaultFileIndex).substringAfterLast('.', "").lowercase()
                val result = Playback(film, line = 0, index = startEpisodeIndex, audio = ext in audioExt)
                val drop = ArrayList<Stream>()
                synchronized(this@MagnetStream) {
                    val old = live
                    val oldPrevious = previous
                    val keep: Stream?
                    if (old != null && old.adopted) {
                        keep = old
                        oldPrevious?.let(drop::add)
                    } else {
                        keep = oldPrevious
                        old?.let(drop::add)
                    }
                    live = stream
                    previous = keep
                }
                published = true
                retired = drop
                result
            } catch (_: LinkageError) { throw UserProblem("当前系统不支持磁力播放") }
            finally {
                if (!published) {
                    runCatching { manager.stop() }
                    erase(directory)
                }
            }
        }
        retired.forEach { runCatching { it.stop() } }
        playback
    }
    fun close(id: String) {
        cleanup.launch {
            val target = synchronized(this@MagnetStream) {
                val current = live
                val old = previous
                when {
                    current?.directory?.name == id -> {
                        live = old
                        previous = null
                        current
                    }
                    old?.directory?.name == id -> {
                        previous = null
                        old
                    }
                    else -> null
                }
            }
            target?.let { runCatching { it.stop() } }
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
            val keep = synchronized(this@MagnetStream) { setOfNotNull(live?.directory,previous?.directory) }
            context.cacheDir.listFiles()?.filter { it.name.startsWith("p2p-") && it !in keep }?.forEach { runCatching { erase(it) } }
        } }
    }
    fun source(id: String) = DataSource.Factory { Reader(id) }
    private data class FileEntry(val index: Int, val file: File, val offset: Long, val length: Long)
    private class Stream(
        val manager: SessionManager,
        val torrent: TorrentHandle,
        val directory: File,
        val numFiles: Int,
        val piece: Int,
        val entries: Map<Int, FileEntry>,
        val defaultIndex: Int
    ) {
        private var closed = false
        private var activeIndex = -1
        @Volatile var adopted = false
        @Synchronized fun focusFile(index: Int): FileEntry? {
            if (closed || !torrent.isValid) return null
            val entry = entries[index] ?: entries[defaultIndex] ?: return null
            if (activeIndex != entry.index) {
                activeIndex = entry.index
                val priority = Array(numFiles) { if (it == entry.index) Priority.DEFAULT else Priority.IGNORE }
                runCatching { torrent.prioritizeFiles(priority) }
            }
            return entry
        }
        @Synchronized fun stop() {
            if (closed) return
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
        private var entry: FileEntry? = null
        private var file: RandomAccessFile? = null
        private var uri: Uri? = null
        private var position = 0L
        private var remaining = 0L
        override fun getUri() = uri
        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            var retire: Stream? = null
            val item = synchronized(this@MagnetStream) {
                val active = live?.takeIf { it.directory.name == id } ?: throw IOException("No active stream")
                active.adopted = true
                val old = previous
                if (old != null && old !== active) {
                    previous = null
                    retire = old
                }
                active
            }
            retire?.let { cleanup.launch { runCatching { it.stop() } } }
            val requestedIndex = dataSpec.uri.pathSegments.getOrNull(1)?.toIntOrNull() ?: item.defaultIndex
            val target = item.focusFile(requestedIndex) ?: throw IOException("File unavailable")
            position = dataSpec.position
            if (position > target.length) throw EOFException()
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) target.length - position else minOf(target.length - position, dataSpec.length)
            uri = dataSpec.uri
            stream = item
            entry = target
            transferStarted(dataSpec)
            return remaining
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val input = stream ?: throw IOException("Stream closed")
            val target = entry ?: throw IOException("Stream closed")
            val cursor = target.offset + position
            val piece = (cursor / input.piece).toInt()
            val cap = minOf(length.toLong(), remaining, input.piece - cursor % input.piece).toInt()
            val until = SystemClock.elapsedRealtime() + 30000
            var urgent = true
            while (!input.ready(piece, urgent) || !target.file.exists() || target.file.length() < position + cap) {
                urgent = false
                if (SystemClock.elapsedRealtime() > until) throw IOException("Piece timeout")
                try { Thread.sleep(75) } catch (_: InterruptedException) { throw InterruptedIOException() }
            }
            val reader = file ?: RandomAccessFile(target.file, "r").also { file = it }
            reader.seek(position)
            reader.readFully(buffer, offset, cap)
            position += cap
            remaining -= cap
            bytesTransferred(cap)
            return cap
        }
        override fun close() {
            try { file?.close() } finally {
                file = null; uri = null; entry = null
                if (stream != null) { stream = null; transferEnded() }
            }
        }
    }
}
