package cn.liuguang.cinema

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.data.sha256
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Use the platform Keystore in a fresh debug-only directory. No repository or network needed. */
class VaultDeviceTest {
    private fun withVault(test: suspend (Context,File) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val dir = File(app.cacheDir,"qa-vault-" + System.nanoTime())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
        }
        try { runBlocking { test(context,File(dir,"vault")) } }
        finally { dir.deleteRecursively() }
    }

    @Test fun authenticatedRecordsCrossKeystoreBoundaries() = withVault { context, directory ->
        val writer = Vault(context)
        val name = "size-check"
        val file = File(directory,name.sha256())
        for (size in listOf(8,16,60,64,128,450,800,2048)) {
            // Distinct 1 KiB blocks catch repeated, missing and out-of-order segments.
            val value = (0 until size).joinToString("") { i -> i.toString().padStart(8,'0') + "数据AB".repeat(127) }
            writer.put(name,value)
            writer.flush()
            assertEquals(size * 1024L + 12 + 16,file.length())
            val reader = Vault(context)
            assertTrue("Mismatch at $size KiB",reader.string(name) == value)
            assertTrue(reader.errors.value.isEmpty())
            InstrumentationRegistry.getInstrumentation().sendStatus(0,Bundle().apply {
                putString("stream","\nQA authenticated record $size KiB round trip\n")
            })
        }
    }

    @Test fun corruptedTruncatedOrMisplacedCiphertextNeverYieldsPartialData() = withVault { context, directory ->
        val name = "integrity-check"
        val value = "旧版格式与完整性".repeat(8401)
        val writer = Vault(context)
        writer.put(name,value)
        writer.flush()
        val file = File(directory,name.sha256())
        val original = file.readBytes()
        fun reject(key: String, bytes: ByteArray) {
            File(directory,key.sha256()).writeBytes(bytes)
            val reader = Vault(context)
            assertTrue(reader.string(key).isEmpty())
            assertTrue(reader.errors.value.isNotEmpty())
        }
        reject("wrong-record",original)
        reject(name,original.copyOf(11))
        reject(name,original.copyOf(original.size-1))
        reject(name,original.clone().apply { this[65536] = (this[65536].toInt() xor 1).toByte() })
        file.writeBytes(original)
        assertTrue(Vault(context).string(name) == value)
    }
}
