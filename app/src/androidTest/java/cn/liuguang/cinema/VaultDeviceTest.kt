package cn.liuguang.cinema

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import org.json.JSONObject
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

    @Test fun episodeHistoryRetainsThirtyNewestAndReadsNormalizedLegacyNames() = withVault { context, _ ->
        val writer = Vault(context)
        val film = Film("test","series","合成剧集",lines = listOf(Line("原画",(1..36).map { Episode("第${it}集","https://example.org/$it.mp4") })))
        val progress = JSONObject()
        for (i in 1..35) progress.put(film.identity + ":" + "第${i}集".sha256(),
            Resume("原画","第${i}集",i * 1000L,100_000).json().put("updated",i.toLong()))
        writer.put("progress",progress)
        writer.record(Playback(film,index = 35),41_412,100_000)
        assertEquals(30,writer.json("progress").keys().asSequence().count { it.startsWith(film.identity + ":") })
        assertEquals(0L,writer.resume(film,"第6集").position)
        assertEquals(7000L,writer.resume(film,"EP07").position)
        assertEquals(41_412L,writer.resume(film).position)
        writer.flush()
        val restored = Vault(context)
        assertEquals(41_412L,restored.resume(film,"第３６集").position)
        assertEquals(film.identity,restored.bookmarked("history").single().identity)
        val before = restored.string("progress")
        restored.put("private",true)
        restored.record(Playback(film,index = 1),90_000,100_000)
        assertEquals(before,restored.string("progress"))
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
