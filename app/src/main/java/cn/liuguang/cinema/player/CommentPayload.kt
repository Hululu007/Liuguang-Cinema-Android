package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.bounded
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** The XML endpoint can return unlabelled raw deflate, zlib, gzip or plain XML.
 * Never inflate on the UI thread and never pass compressed bytes to a JSON parser. */
internal object CommentPayload {
    const val LIMIT=6*1024*1024

    fun decode(data: ByteArray, limit: Int=LIMIT): String {
        if (data.size>limit) throw UserProblem("弹幕文件过大")
        if (data.isEmpty()) return ""
        val prefix=String(data,0,minOf(data.size,128),Charsets.UTF_8).trimStart('\uFEFF').trimStart()
        if (prefix.startsWith('<') || prefix.startsWith('[') || prefix.startsWith('{') || prefix.isBlank())
            return data.toString(Charsets.UTF_8).trimStart('\uFEFF')
        fun text(bytes: ByteArray): String {
            val decoded=bytes.toString(Charsets.UTF_8).trimStart('\uFEFF').trimStart()
            if (!decoded.startsWith('<') && !decoded.startsWith('[') && !decoded.startsWith('{'))
                throw IOException("Invalid comment document")
            return decoded
        }
        if (data.size>=2 && data[0]==0x1f.toByte() && data[1]==0x8b.toByte()) {
            return text(GZIPInputStream(data.inputStream()).use { it.bounded(limit) })
        }
        val zlib=data.size>1 && (data[0].toInt() and 15)==8 &&
            ((data[0].toInt() and 255)*256+(data[1].toInt() and 255))%31==0
        for (raw in listOf(!zlib,zlib)) {
            val inflater=Inflater(raw)
            try {
                val bytes=InflaterInputStream(data.inputStream(),inflater).use { it.bounded(limit) }
                if (inflater.finished()) return text(bytes)
            } catch (_: IOException) {
                // Some responses omit the zlib header even when labelled "deflate".
            } finally { inflater.end() }
        }
        throw UserProblem("弹幕格式无法识别，请稍后重试或更换来源")
    }
}
