package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.sha256
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Parsed public comments only. A route holds an opaque provider episode id, never a
 * playback URL, account, title, local path, credential or untrusted executable data. */
internal class CommentArchive(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val entries: Int = 160,
    private val budget: Long = 96L * 1024 * 1024
) {
    data class Record(val cues: List<TimedText.Cue> = emptyList(), val source: CommentSource? = null, val id: String = "") {
        val miss get() = source == null && cues.isEmpty()
    }
    private val mutex = Mutex()
    private val generation = AtomicLong()
    fun invalidate() { generation.incrementAndGet() }
    fun session(namespace: String, refresh: Boolean = false) = Session(generation.get(),namespace.sha256(),refresh)

    inner class Session internal constructor(private val epoch: Long, private val scope: String, private val refresh: Boolean) {
        private fun file(key: String) = File(directory,("$scope/$key").sha256()+".dm")
        suspend fun read(key: String): Record? {
            if (refresh || epoch!=generation.get()) return null
            return withContext(Dispatchers.IO) {
                mutex.withLock {
                    if (epoch!=generation.get()) return@withLock null
                    val file=file(key)
                    try {
                        if (!file.isFile) return@withLock null
                        require(file.length() in 1..MAX_BYTES.toLong())
                        val result = file.inputStream().buffered().use { input ->
                            val sum=CRC32()
                            val data=DataInputStream(CheckedInputStream(input,sum))
                            require(data.readInt()==FORMAT)
                            val age=clock()-data.readLong()
                            val source=data.readUTF().takeIf { it.isNotEmpty() }?.let { CommentSource.valueOf(it) }
                            val id=data.readUTF()
                            require(if (source==null) id.isEmpty() else ID.matches(id))
                            val count=data.readInt()
                            require(count in 0..MAX_CUES)
                            require(age in 0 until (if (count==0 && source==null) EMPTY_TTL else TTL))
                            var previous = -1L
                            val cues=List(count) { i ->
                                if (i%128==0) ensureActive()
                                val cue=data.readCue()
                                require(cue.start>=previous)
                                previous=cue.start
                                cue
                            }
                            require(sum.value==data.readLong() && data.read()==-1)
                            Record(cues,source,id)
                        }
                        ensureActive()
                        result.takeIf { epoch==generation.get() }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { file.delete(); null }
                }
            }
        }

        suspend fun write(key: String, value: Record) {
            if (epoch!=generation.get() || value.cues.size>MAX_CUES) return
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    if (epoch!=generation.get()) return@withLock
                    var pending: File? = null
                    try {
                        if (!directory.isDirectory && !directory.mkdirs()) return@withLock
                        val target=file(key)
                        val temp=File.createTempFile("write-",".part",directory)
                        pending=temp
                        val now=clock()
                        temp.outputStream().buffered().use { stream ->
                            val sum=CRC32()
                            val data=DataOutputStream(CheckedOutputStream(stream,sum))
                            data.writeInt(FORMAT)
                            data.writeLong(now)
                            data.writeUTF(value.source?.name.orEmpty())
                            require(if (value.source==null) value.id.isEmpty() else ID.matches(value.id))
                            data.writeUTF(value.id)
                            data.writeInt(value.cues.size)
                            for ((i,cue) in value.cues.withIndex()) {
                                if (i%128==0) ensureActive()
                                data.writeCue(cue)
                                if (data.size()>MAX_BYTES-8) return@withLock
                            }
                            data.writeLong(sum.value)
                        }
                        ensureActive()
                        if (epoch!=generation.get() || temp.length()>budget) return@withLock
                        Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
                        pending=null
                        target.setLastModified(now)
                        trim(now,target)
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* A full or unwritable cache must never fail playback. */ }
                    finally { pending?.delete() }
                }
            }
        }
    }

    private fun files() = directory.listFiles()?.filter { it.isFile && (it.extension=="dm" || it.extension=="part") }.orEmpty()
    private fun trim(now: Long, newest: File? = null): Long {
        var used=0L
        var count=0
        for (file in files().sortedByDescending { if (it==newest) Long.MAX_VALUE else it.lastModified() }) {
            val bytes=file.length()
            val age=now-file.lastModified()
            if (file.extension=="part" || bytes !in 1..MAX_BYTES.toLong() ||
                age !in 0 until (if (bytes==EMPTY_BYTES) EMPTY_TTL else TTL) ||
                count>=entries || used+bytes>budget) {
                if (file.delete()) continue
            }
            count++
            used+=bytes
        }
        return used
    }
    suspend fun size(): Long = withContext(Dispatchers.IO) { mutex.withLock { trim(clock()) } }
    suspend fun clear(): Long = withContext(Dispatchers.IO) {
        mutex.withLock {
            invalidate()
            files().filterNot { it.delete() }.sumOf { it.length() }
        }
    }

    private fun DataOutputStream.writeCue(cue: TimedText.Cue) {
        require(cue.text.length in 1..512)
        writeLong(cue.start)
        writeLong(cue.end)
        writeByte(cue.mode)
        writeInt(cue.color)
        writeUTF(cue.text)
        if (cue.mode==TimedText.Cue.SPECIAL) with(requireNotNull(cue.motion)) {
            writeFloat(startX); writeFloat(startY); writeFloat(endX); writeFloat(endY)
            writeFloat(fromAlpha); writeFloat(toAlpha); writeFloat(rotation)
            writeInt(delay); writeInt(travel)
        }
    }
    private fun DataInputStream.readCue(): TimedText.Cue {
        val start=readLong()
        val end=readLong()
        val mode=readUnsignedByte()
        val color=readInt()
        val text=readUTF()
        require(start in 0L..86_400_000L && end-start in 1L..15_000L && text.length in 1..512)
        require(mode==1 || mode in 4..7)
        val motion=if (mode==TimedText.Cue.SPECIAL) TimedText.Motion(readFloat(),readFloat(),readFloat(),
            readFloat(),readFloat(),readFloat(),readFloat(),readInt(),readInt()) else null
        return TimedText.Cue(start,end,text,color,mode,motion)
    }

    companion object {
        private const val FORMAT = 0x4c444d01
        private const val EMPTY_BYTES = 4L+8+2+2+4+8
        private const val MAX_BYTES = 16*1024*1024
        private const val MAX_CUES = 30_000
        private const val TTL = 48L*60*60*1000
        private const val EMPTY_TTL = 15L*60*1000
        private val ID=Regex("[0-9A-Za-z_-]{1,96}")
    }
}
