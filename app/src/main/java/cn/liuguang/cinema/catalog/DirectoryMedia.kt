package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.player.CloudRangeRequest
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

/** A proxy endpoint can represent a single-use file or a long-lived stream.
 * Let the actual reader be the first caller except when the payload is a
 * declared playlist or a candidate for verified, switchable FLV tiers. */
internal object DirectoryMedia {
    private val manifest = Regex("""(?i)(?:^|[./=_-])(?:m3u8|mpd|mpegurl|dash\+xml)(?:$|[?#&/])""")
    fun playlist(params: Map<String,String>): Boolean = params.any { (key,value) ->
        key.lowercase(Locale.ROOT) in setOf("type","format","mime","url","path","do","ext","file","playlist") &&
            value.length <= 16384 && manifest.containsMatchIn(value)
    }

    private val interval = Regex("""(?i)bytes ([0-9]{1,19})-([0-9]{1,19})/([0-9]{1,19}|\*)""")
    private val streamTypes = setOf("application/octet-stream","application/mp4","application/ogg","application/webm")
    private val framingHeaders = setOf("content-length","content-range","content-type","transfer-encoding","content-encoding")
    private val flvTypes = setOf(LiveFlv.MIME,"video/flv","application/x-flv")

    /** A validated FLV prefix starts a live pipe. Its nine bytes are neither
     * a finite body nor a byte range of the stream that follows. */
    fun liveHeaders(headers: Map<String,String>): Map<String,String> = headers.filterKeys {
        !it.equals("Content-Length",true) && !it.equals("Content-Range",true)
    }

    /** Check framing fields before converting a component's maps to JSON. A later
     * map must not overwrite, truncate or hide a conflicting length or offset. */
    fun addHeader(headers: MutableMap<String,String>, key: String, value: Any) {
        val name = key.trim().lowercase(Locale.ROOT)
        if (name !in framingHeaders) {
            if (headers.size < 64) headers[key.take(128)] = value.toString().take(4096)
            return
        }
        val raw = when (value) {
            is Collection<*> -> value.singleOrNull()
            is Array<*> -> value.singleOrNull()
            else -> value
        }?.toString()?.trim(' ','\t')
        if (key != key.trim() || raw.isNullOrEmpty() || raw.length > 4096 || raw.any(Char::isISOControl) ||
            headers.size >= 64 || headers.keys.any { it.equals(name,true) }) throw IOException("Invalid proxy framing")
        headers[key] = raw
    }

    data class Frame(val bytes: Long, val stream: Boolean, val start: Long? = null, val total: Long? = null) {
        fun matches(request: String?): Boolean {
            // Range is advisory. An upstream 200 still represents the whole object.
            if (start == null) return true
            val requested = request?.let { CloudRangeRequest.parse(it) } ?: return false
            if (total != null) {
                val exact = requested.resolve(total) ?: return false
                return exact.first == start && exact.length == bytes
            }
            // A suffix cannot be located without a known complete length.
            return requested.first == start && (requested.last == null || requested.last == start + (bytes - 1))
        }
    }

    /** Null rejects invalid framing even for a bounded reply. Only an eligible
     * media type may switch to the pipe. -1 uses connection-close framing. */
    fun frame(status: Int, type: String, headers: Map<String,String>, verifiedFlv: Boolean = false): Frame? {
        if (status != 200 && status != 206) return null
        val mime = type.substringBefore(';').trim().lowercase(Locale.ROOT)
        val normalized = mutableMapOf<String,String>()
        for ((key,value) in headers) {
            val name = key.trim().lowercase(Locale.ROOT)
            if (name !in framingHeaders) continue
            if (key != key.trim() || value.isBlank() || value.any(Char::isISOControl) ||
                normalized.put(name,value.trim()) != null) return null
        }
        if ("transfer-encoding" in normalized && ("content-length" in normalized ||
            !normalized["transfer-encoding"].equals("chunked",true))) return null
        val identity = normalized["content-encoding"]?.equals("identity",true) != false
        val declared = normalized["content-type"]?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val effective = when {
            declared == null || declared == "application/octet-stream" || declared == mime -> mime
            verifiedFlv && status == 200 && declared in flvTypes && mime in flvTypes -> mime
            mime == "application/octet-stream" -> declared
            else -> return null
        }
        val stream = identity && "mpegurl" !in effective &&
            (effective in streamTypes || effective.startsWith("video/") || effective.startsWith("audio/"))
        val length = normalized["content-length"]?.let { raw ->
            raw.takeIf { it.length in 1..19 && it.all { c -> c in '0'..'9' } }?.toLongOrNull() ?: return null
        }
        val field = normalized["content-range"]
        if (status == 200) return if (field != null) null else Frame(length ?: -1L,stream)
        if (!identity || effective.startsWith("multipart/")) return null
        val range = interval.matchEntire(field ?: return null)?.groupValues ?: return null
        val start = range[1].toLongOrNull() ?: return null
        val end = range[2].toLongOrNull() ?: return null
        val total = if (range[3] == "*") null else range[3].toLongOrNull() ?: return null
        if (end < start || end == Long.MAX_VALUE || total != null && end >= total) return null
        val bytes = end - start + 1
        return if (length != null && length != bytes) null else Frame(bytes,stream,start,total)
    }

    fun length(status: Int, type: String, headers: Map<String,String>): Long? =
        frame(status,type,headers)?.takeIf { it.stream }?.bytes

    fun binary(reader: BufferedInputStream, length: Long, start: Long = 0): Boolean {
        // Small finite objects (keys, images, subtitles) keep their exact frame.
        if (length in 0..65536) return false
        // A seek starts in arbitrary compressed data, never at a document header.
        if (start > 0) return true
        reader.mark(64)
        return try {
            repeat(64) {
                val byte = reader.read()
                if (byte == -1) return false
                if (byte !in listOf(9,10,13,32,0xef,0xbb,0xbf))
                    return byte != '#'.code && byte != '<'.code && byte != '{'.code && byte != '['.code
            }
            false
        } finally { reader.reset() }
    }

    fun copy(reader: BufferedInputStream, target: OutputStream, length: Long) {
        require(length >= -1)
        val buffer = ByteArray(64 * 1024)
        var left = length
        while (left != 0L) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val size = if (left < 0) buffer.size else minOf(left,buffer.size.toLong()).toInt()
            val read = reader.read(buffer,0,size)
            if (read < 0 && left < 0) break
            if (read <= 0) throw EOFException("Incomplete directory response")
            target.write(buffer,0,read)
            if (left > 0) left -= read
        }
    }
}
