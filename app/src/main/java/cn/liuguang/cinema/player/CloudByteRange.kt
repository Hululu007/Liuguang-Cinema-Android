package cn.liuguang.cinema.player

import okhttp3.Response
import java.io.EOFException
import java.io.InputStream
import java.net.ProtocolException

/** A single downstream byte range, before the file size is known. No multipart responses. */
internal data class CloudRangeRequest(val first: Long?,val last: Long?) {
    fun resolve(total: Long): CloudByteRange? {
        if (total <= 0) return null
        val start = first ?: (total - requireNotNull(last)).coerceAtLeast(0)
        if (start >= total) return null
        val end = if (first == null || last == null) total - 1 else minOf(last,total - 1)
        return CloudByteRange(start,end,total)
    }

    companion object {
        private val spec = Regex("""bytes=([0-9]*)-([0-9]*)""",RegexOption.IGNORE_CASE)
        fun parse(header: String): CloudRangeRequest? {
            val (a,b) = spec.matchEntire(header.trim())?.destructured ?: return null
            val first = if (a.isEmpty()) null else a.toLongOrNull() ?: return null
            val last = if (b.isEmpty()) null else b.toLongOrNull() ?: return null
            if (first == null && (last == null || last == 0L)) return null
            if (first != null && last != null && last < first) return null
            return CloudRangeRequest(first,last)
        }
    }
}

internal data class CloudByteRange(val first: Long,val last: Long,val total: Long) {
    init { require(first >= 0 && first <= last && last < total) }
    val length get() = last - first + 1
    val header get() = "bytes=$first-$last"
    val contentRange get() = "bytes $first-$last/$total"

    fun chunk(position: Long,limit: Int): CloudByteRange {
        // Even an end near Long.MAX_VALUE must never wrap back into the file.
        return CloudByteRange(position,position + minOf(last-position,limit-1L),total)
    }

    companion object {
        private val field = Regex("""bytes[ \t]+([0-9]+)-([0-9]+)/([0-9]+)""",RegexOption.IGNORE_CASE)
        fun from(response: Response): CloudByteRange {
            if (response.code != 206) throw ProtocolException("Expected a partial response")
            val header = response.headers("Content-Range").singleOrNull()
            val match = header?.let(field::matchEntire) ?: throw ProtocolException("Missing or ambiguous Content-Range")
            val (first,last,total) = match.destructured
            val start = first.toLongOrNull() ?: throw ProtocolException("Invalid range start")
            val end = last.toLongOrNull() ?: throw ProtocolException("Invalid range end")
            val size = total.toLongOrNull() ?: throw ProtocolException("Invalid range size")
            if (start > end || end >= size) throw ProtocolException("Impossible Content-Range")
            return CloudByteRange(start,end,size).also { slice ->
                val length = response.identityLength()
                if (length != null && length != slice.length) throw ProtocolException("Conflicting range length")
            }
        }
    }
}

/** Offsets always refer to the original identity representation, never a compressed body. */
internal fun Response.identityLength(): Long? {
    if (headers("ETag").size > 1 || headers("Last-Modified").size > 1 ||
        headers("Content-Type").distinct().size > 1) throw ProtocolException("Ambiguous media representation")
    if (headers("Content-Encoding").any { !it.equals("identity",true) } ||
        header("Content-Type")?.startsWith("multipart/",true) == true ||
        code == 200 && header("Content-Range") != null) throw ProtocolException("Unexpected media representation")
    val transfer = headers("Transfer-Encoding")
    if (transfer.isNotEmpty() && !transfer.singleOrNull().equals("chunked",true))
        throw ProtocolException("Unsupported transfer encoding")
    val values = headers("Content-Length")
    if (values.isEmpty()) return null
    val field = values.singleOrNull()
    if (field.isNullOrEmpty() || field.any { it !in '0'..'9' } || header("Transfer-Encoding") != null)
        throw ProtocolException("Ambiguous Content-Length")
    return field.toLongOrNull() ?: throw ProtocolException("Invalid Content-Length")
}

/** Allocate exactly a locally budgeted chunk. For chunked HTTP this also checks the final EOF. */
internal fun InputStream.readCloudChunk(expected: Int): ByteArray =
    ByteArray(expected).also { readCloudChunk(it,expected) }

internal fun InputStream.readCloudChunk(bytes: ByteArray,expected: Int) {
    readCloudBytes(bytes,expected)
    if (read() != -1) throw ProtocolException("Oversized media range")
}

/** A direct GET can have a further suffix after the requested bytes. */
internal fun InputStream.readCloudBytes(bytes: ByteArray,expected: Int) {
    require(expected in 1..bytes.size)
    var offset = 0
    while (offset < expected) {
        val read = read(bytes,offset,expected-offset)
        if (read <= 0) throw EOFException("Incomplete media range")
        offset += read
    }
}
