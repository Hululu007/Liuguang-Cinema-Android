package cn.liuguang.cinema.data

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Semaphore
import okio.utf8Size

/** The payload is UTF-8 text. The HTTP envelope can expand each byte into a JSON \uXXXX escape. */
internal object TvPushPayload {
    const val MAX_KIB = 512
    const val MAX_CONTENT_BYTES = MAX_KIB * 1024
    const val MAX_BODY_BYTES = MAX_CONTENT_BYTES * 6 + 4096
    const val MAX_NAME_CHARS = 80

    // At most one worst-case escaped document or several ordinary documents in
    // flight across TV sessions. Reserve before constructing a JSON string.
    private val decodingBytes = Semaphore(MAX_BODY_BYTES)

    class Rejected(val status: Int,override val message: String) : IOException(message)
    fun invalid(): Nothing = throw Rejected(400,"请求格式无效")
    fun forbidden(): Nothing = throw Rejected(403,"会话已过期，请重新扫码")
    private fun oversize(): Nothing = throw Rejected(413,"内容不能超过 $MAX_KIB KB")

    // Exact EOF even when a complete-looking object arrives before Content-Length.
    // Limit the reader before decoding. Never buffer another copy of the entire JSON.
    private class Body(private val input: InputStream, private var left: Int) : InputStream() {
        override fun read(): Int {
            if (left == 0) return -1
            val b = input.read()
            if (b < 0) throw EOFException()
            left--
            return b
        }
        override fun read(bytes: ByteArray,offset: Int,length: Int): Int {
            if (length == 0) return 0
            if (left == 0) return -1
            val n = input.read(bytes,offset,minOf(length,left))
            if (n <= 0) throw EOFException()
            left -= n
            return n
        }
    }

    private fun requireUnicode(text: String) {
        var pos = 0
        while (pos < text.length) {
            val char = text[pos++]
            if (char.isHighSurrogate()) {
                if (pos >= text.length || !text[pos++].isLowSurrogate()) invalid()
            } else if (char.isLowSurrogate()) invalid()
        }
    }

    fun read(input: InputStream,request: LocalHttpRequest,token: String): TvPushServer.PushItem {
        val tokens = request.target.substringAfter('?',"").split('&').filter { it.startsWith("t=") }
        val queryToken = tokens.singleOrNull()?.substringAfter('=')
        if (tokens.isNotEmpty() && queryToken != token) forbidden()
        val declared = request.length ?: invalid()
        val size = declared.toLongOrNull() ?: oversize()
        if (size > MAX_BODY_BYTES) oversize()
        if (size <= 0) invalid()
        val bytes = size.toInt()
        if (!decodingBytes.tryAcquire(bytes)) throw Rejected(503,"电视正在处理其他上传，请稍后重试")
        return try {
            decode(input,bytes,token,queryToken)
        } finally {
            decodingBytes.release(bytes)
        }
    }

    private fun decode(input: InputStream,size: Int,token: String,queryToken: String?): TvPushServer.PushItem {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        var type = "repo"
        var name = ""
        var raw = ""
        var bodyToken: String? = null
        val seen = mutableSetOf<String>()
        JsonReader(InputStreamReader(Body(input,size),decoder)).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (!seen.add(key) || reader.peek() != JsonToken.STRING) invalid()
                when (key) {
                    "type" -> {
                        val field = reader.nextString()
                        if (field.length > 32) invalid()
                        type = field.trim().lowercase()
                    }
                    "name" -> name = reader.nextString().trim().take(MAX_NAME_CHARS).dropLastWhile { it.isHighSurrogate() }
                    "content" -> raw = reader.nextString()
                    "token" -> bodyToken = reader.nextString()
                    else -> invalid()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) invalid()
        }
        if ((bodyToken ?: queryToken) != token) forbidden()
        if (type != "file" && type != "repo" && type != "media") invalid()
        // Count before trims. In particular trailing spaces and line breaks belong to the upload.
        if (raw.length > MAX_CONTENT_BYTES || raw.utf8Size() > MAX_CONTENT_BYTES) oversize()
        requireUnicode(raw)
        requireUnicode(name)
        if (raw.isBlank()) throw Rejected(400,"请先输入链接或选择配置文件")
        return TvPushServer.PushItem(type,if (type == "file") raw else raw.trim(),name)
    }
}
