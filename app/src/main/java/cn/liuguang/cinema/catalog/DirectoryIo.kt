package cn.liuguang.cinema.catalog

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import cn.liuguang.cinema.data.UserProblem
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** FileInputStream.read is not interruptible. Check cancellation between bounded
 * pipe operations even if a guest keeps a duplicate descriptor indefinitely. */
internal object DirectoryIo {
    private suspend fun ready(poll: StructPollfd) {
        val fds = arrayOf(poll)
        while (true) {
            currentCoroutineContext().ensureActive()
            if (Os.poll(fds,125) == 0) continue
            val flags = poll.revents.toInt()
            if (flags and poll.events.toInt() != 0) return
            if (flags and OsConstants.POLLHUP != 0 && poll.events.toInt() == OsConstants.POLLIN) return
            throw IOException("directory closed")
        }
    }

    suspend fun receive(pipe: ParcelFileDescriptor): String {
        val poll = StructPollfd().apply { fd=pipe.fileDescriptor; events=OsConstants.POLLIN.toShort() }
        val out = ByteArrayOutputStream()
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { stream ->
            val buffer = ByteArray(16384)
            while (true) {
                ready(poll)
                val n = stream.read(buffer)
                if (n < 0) break
                if (out.size()+n > 2*1024*1024) throw UserProblem("目录内容过大，请切换站点")
                out.write(buffer,0,n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    suspend fun send(pipe: ParcelFileDescriptor, bytes: ByteArray) {
        val poll = StructPollfd().apply { fd=pipe.fileDescriptor; events=OsConstants.POLLOUT.toShort() }
        ParcelFileDescriptor.AutoCloseOutputStream(pipe).use { stream ->
            var at=0
            while (at < bytes.size) {
                ready(poll)
                val length = minOf(4096, bytes.size-at)
                stream.write(bytes,at,length)
                at+=length
            }
        }
    }
}
