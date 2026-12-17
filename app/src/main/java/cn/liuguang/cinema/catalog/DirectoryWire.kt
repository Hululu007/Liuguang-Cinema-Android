package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.text
import java.nio.ByteBuffer
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject

/** Framed response for the isolated directory HTTP bridge: a 4-byte big-endian metadata
 * length followed by UTF-8 JSON metadata and the raw response body. */
internal data class WireResponse(
    val code: Int,
    val message: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray
) {
    fun headers(): Headers = Headers.Builder().apply {
        for ((name, value) in headers) add(name, value)
    }.build()
}

internal object DirectoryWire {
    private const val MAX_META = 64 * 1024

    fun encode(code: Int, message: String, url: String, headers: Headers, body: ByteArray): ByteArray {
        val pairs = JSONArray()
        for (i in 0 until headers.size) pairs.put(JSONArray().put(headers.name(i)).put(headers.value(i)))
        val meta = JSONObject().put("code", code).put("message", message.take(1024))
            .put("url", url).put("headers", pairs).toString().toByteArray(Charsets.UTF_8)
        require(meta.size <= MAX_META)
        return ByteBuffer.allocate(4 + meta.size + body.size).putInt(meta.size).put(meta).put(body).array()
    }

    fun decode(bytes: ByteArray): WireResponse? {
        if (bytes.size < 4) return null
        val metaLength = ByteBuffer.wrap(bytes, 0, 4).int
        if (metaLength !in 2..MAX_META || bytes.size < 4 + metaLength) return null
        val meta = JSONObject(String(bytes, 4, metaLength, Charsets.UTF_8))
        val pairs = ArrayList<Pair<String, String>>()
        val rows = meta.optJSONArray("headers") ?: JSONArray()
        for (i in 0 until minOf(128, rows.length())) {
            val row = rows.optJSONArray(i) ?: continue
            val name = row.optString(0)
            val value = row.optString(1)
            if (name.isNotBlank()) pairs += name to value
        }
        return WireResponse(meta.optInt("code", 200), meta.optString("message"), meta.optString("url"),
            pairs, bytes.copyOfRange(4 + metaLength, bytes.size))
    }

    fun safeHeaders(json: JSONObject?, limit: Int = 8192): Map<String, String> {
        if (json == null) return emptyMap()
        val out = linkedMapOf<String, String>()
        var total = 0
        for (key in json.keys()) {
            if (out.size >= 64 || !key.matches(Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}"))) continue
            val value = json.text(key)
            if (value.length !in 1..4096 || value.any { it.isISOControl() || it == '\r' || it == '\n' }) continue
            total += key.length + value.length + 4
            if (total > limit) break
            out[key] = value
        }
        return out
    }
}
