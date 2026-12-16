package cn.liuguang.cinema.data

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** v1 fixes the KDF and work factor. A file cannot choose either or force unbounded allocation. */
internal object BackupFile {
    private val version = "LGC-ANDR-1".toByteArray(Charsets.US_ASCII)
    private const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    const val LIMIT = 4 * 1024 * 1024
    private val offset = version.size + SALT + IV
    private val random = SecureRandom()

    private fun cipher(password: CharArray, header: ByteArray, mode: Int): Cipher {
        if (password.size !in 8..128) throw UserProblem("请使用 8 至 128 位备份密码")
        val spec = PBEKeySpec(password,header.copyOfRange(version.size,version.size + SALT),600_000,256)
        val encoded = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        val key = try { SecretKeySpec(encoded,"AES") } finally { encoded.fill(0) }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode,key,GCMParameterSpec(TAG * 8,header,offset - IV,IV))
            updateAAD(header)
        }
    }
    fun encrypt(bytes: ByteArray, password: CharArray): ByteArray {
        if (bytes.size !in 1..LIMIT - offset - TAG) throw UserProblem("备份超过 4 MB，请分开导出")
        val header = version + ByteArray(SALT + IV).also(random::nextBytes)
        return header + cipher(password,header,Cipher.ENCRYPT_MODE).doFinal(bytes)
    }
    fun decrypt(bytes: ByteArray, password: CharArray): ByteArray {
        if (bytes.size !in (offset + TAG + 1)..LIMIT || !bytes.copyOf(version.size).contentEquals(version))
            throw UserProblem("请选择流光影院 Android 加密备份")
        try {
            return cipher(password,bytes.copyOf(offset),Cipher.DECRYPT_MODE).doFinal(bytes,offset,bytes.size-offset)
        } catch (_: GeneralSecurityException) {
            throw UserProblem("备份密码有误或文件已损坏")
        }
    }
}
