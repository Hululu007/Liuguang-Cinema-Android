package cn.liuguang.cinema.catalog

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.json.JSONObject

/** Native directory responses use an existing private Binder pipe. Only the
 * small metadata record is UTF-8, the payload is never Base64 or JSON text.
 * Max one segment in memory. Validate sizes before allocating and before publish. */
internal class DirectoryProxyFrame(metadata: JSONObject, private val body: ByteArray) {
    private val header = metadata.put("bytes",body.size).toString().toByteArray(Charsets.UTF_8)
    init {
        require(body.size <= MAX_BODY && header.size <= MAX_HEADER && header.none { it == 10.toByte() })
    }

    fun write(out: OutputStream) {
        out.write(header)
        out.write(10)
        out.write(body)
    }

    class Reader {
        private val line = ByteArrayOutputStream()
        private var header: String? = null
        private var bytes: ByteArray? = null
        private var cursor = 0

        fun append(input: ByteArray,count: Int) {
            require(count in 0..input.size)
            var offset = 0
            if (header == null) {
                while (offset < count && input[offset].toInt() != 10) offset++
                if (line.size()+offset > MAX_HEADER) throw IOException("oversized proxy header")
                line.write(input,0,offset)
                if (offset == count) return
                val json = line.toString(Charsets.UTF_8.name())
                val size = JSONObject(json).optLong("bytes",-1L)
                if (size !in 0L..MAX_BODY.toLong()) throw IOException("invalid proxy length")
                header = json
                bytes = ByteArray(size.toInt())
                offset++
            }
            val target = checkNotNull(bytes)
            if (count-offset > target.size-cursor) throw IOException("oversized proxy response")
            input.copyInto(target,cursor,offset,count)
            cursor += count-offset
        }

        fun finish(consume: (ByteArray) -> Unit): String {
            val body = bytes
            if (body == null) {
                val failure = line.toString(Charsets.UTF_8.name())
                if (failure.startsWith("!directory/")) return failure
                throw IOException("missing proxy header")
            }
            if (cursor != body.size) throw IOException("truncated proxy response")
            consume(body)
            return checkNotNull(header)
        }
    }

    companion object {
        const val MAX_BODY = 16*1024*1024
        const val MAX_HEADER = 64*1024
    }
}
