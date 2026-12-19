package cn.liuguang.cinema.data

import java.io.InputStream

/** One request per socket. The local media and TV endpoints never accept chunked requests. */
internal class LocalHttpRequest private constructor(
    val method: String,
    val target: String,
    val range: String?,
    val length: String?
) {
    companion object {
        fun read(input: InputStream, requestLineLimit: Int = 8192,
                 headers: MutableMap<String,String>? = null): LocalHttpRequest? {
            var remaining = 32 * 1024
            fun line(limit: Int = 8192): String? {
                val text = StringBuilder()
                while (remaining-- > 0 && text.length <= limit) {
                    when (val next = input.read()) {
                        -1 -> return null
                        10 -> return text.toString()
                        13 -> return if (remaining-- > 0 && input.read() == 10) text.toString() else null
                        in 0..8, in 11..31, 127 -> return null
                        else -> text.append(next.toChar())
                    }
                }
                return null
            }
            val request = line(requestLineLimit)?.split(' ',limit=3) ?: return null
            if (request.size != 3 || !request[1].startsWith('/') ||
                request[2] != "HTTP/1.1" && request[2] != "HTTP/1.0") return null
            var range: String? = null
            var length: String? = null
            repeat(96) {
                val header = line() ?: return null
                if (header.isEmpty()) return LocalHttpRequest(request[0].uppercase(),request[1],range,length)
                val colon = header.indexOf(':')
                if (colon <= 0) return null
                val name = header.substring(0,colon)
                if (name.any { it.isWhitespace() }) return null
                val lower = name.lowercase()
                if (headers != null) headers[lower] = header.substring(colon+1).trim()
                when (lower) {
                    "transfer-encoding" -> return null
                    "content-length" -> {
                        if (length != null) return null
                        length = header.substring(colon+1).trim()
                        if (length.isNullOrEmpty() || length.orEmpty().any { it !in '0'..'9' }) return null
                    }
                    "range" -> {
                        if (range != null) return null
                        range = header.substring(colon+1).trim()
                    }
                }
            }
            return null
        }
    }
}
