package cn.liuguang.cinema.data

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A config request uses the OkHttp client identity. The generic web UA often returns a
 * landing page. Leave the DNS, redirect, public-only and response-size checks in Net. */
internal object RepositoryTransport {
    private val headers = mapOf("User-Agent" to "okhttp/4.12.0")

    suspend fun fetch(address: String, publicOnly: Boolean, timeoutSeconds: Long = 23) =
        Net.read(address,headers,publicOnly=publicOnly,timeoutSeconds=timeoutSeconds)

    fun content(response: WebResult): String = content(response.bytes,response.headers["Content-Type"].orEmpty())

    /** Keep the binary prefix out of charset detection. A JPEG may contain unrelated
     * comments and markers before the payload following its last end-of-image marker. */
    fun content(bytes: ByteArray, hint: String = ""): String {
        if (bytes.size > RepositoryInput.LIMIT) throw UserProblem("文件超过容量限制")
        if (bytes.size > 4 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()) {
            for (i in bytes.size-3 downTo 2) {
                if (bytes[i] == 0xff.toByte() && bytes[i+1] == 0xd9.toByte())
                    return RepositoryInput.text(bytes.copyOfRange(i+2,bytes.size))
            }
        }
        return RepositoryInput.text(bytes,hint)
    }

    /** TVBox data envelope, not authentication. Both parameters are in the document.
     * No external key, network fallback, execution or recursive decoding. */
    fun unpack(value: String): String? {
        val binaryHeader = value.startsWith("2423")
        if (!binaryHeader && !value.startsWith("$#")) return null
        if (value.length > RepositoryInput.LIMIT) throw invalid()
        try {
            val raw = if (binaryHeader) value.filterNot(Char::isWhitespace) else value
            val start = if (binaryHeader) 4 else 2
            val end = if (binaryHeader) raw.indexOf("2324",start) else raw.indexOf("#$",start)
            val trailer = if (binaryHeader) 26 else 13
            if (end !in (start+1)..(start+512) || end + start + trailer + 32 > raw.length) throw invalid()
            val label = raw.substring(start,end)
            val suffix = raw.takeLast(trailer)
            val key = if (binaryHeader) utf8(unhex(label)) else label
            // The field is 13 bytes, not necessarily an epoch timestamp.
            val iv = if (binaryHeader) unhex(suffix) else suffix.toByteArray()
            if (key.isBlank() || iv.size != 13) throw invalid()
            val payload = raw.substring(end + start,raw.length-trailer).trim()
            if (payload.isEmpty() || payload.length % 32 != 0) throw invalid()
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(field(key),"AES"),IvParameterSpec(iv + byteArrayOf(48,48,48)))
            return utf8(cipher.doFinal(unhex(payload))).trimStart('\uFEFF').trim()
        } catch (_: GeneralSecurityException) { throw invalid() }
        catch (_: java.nio.charset.CharacterCodingException) { throw invalid() }
    }

    private fun invalid() = UserProblem("仓库配置封装不完整或格式不支持，请检查地址或重新获取配置")
    private fun field(value: String) = value.take(16).padEnd(16,'0').toByteArray().copyOf(16)
    private fun utf8(bytes: ByteArray) = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    private fun unhex(value: String): ByteArray {
        if (value.length % 2 != 0) throw invalid()
        return ByteArray(value.length/2) { i ->
            val high = value[i*2].digitToIntOrNull(16) ?: throw invalid()
            val low = value[i*2+1].digitToIntOrNull(16) ?: throw invalid()
            ((high shl 4) or low).toByte()
        }
    }
}
