package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional, disposable emulator only. Supply newline-separated user-approved config URLs in
 * the debug app's private cache. No URLs, document content, names or exceptions in the report.
 * No home navigation, requests to media sites, or trust/launch of downloaded components. */
class RepositoryAddressDeviceTest {
    @Test fun importRefreshAndReopen() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("configTest") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        check(BuildConfig.DEBUG && Build.FINGERPRINT.contains("sdk") && app.packageName.endsWith(".debug"))
        val input = File(app.cacheDir,"qa-configs.txt")
        val urls = try { input.readLines().map(String::trim).filter(String::isNotBlank) }
            finally { input.delete() }
        check(urls.size in 1..12 && urls.all { it.web() && it.length <= 4096 })
        val scratch = File(app.cacheDir,"qa-vault-" + System.nanoTime())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        fun log(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
        runBlocking {
            val vault = Vault(context)
            val source = Catalog(context,vault)
            val failures = mutableListOf<Int>()
            try {
                val batch = RepositoryInput.addresses(urls.joinToString("\r\n"))
                assertTrue(batch == urls.distinct())
                if (args.getString("batch") == "1") {
                    val imported = source.importAddresses(batch)
                    log("batch=${batch.size} imported=${imported.entries.size} failed=${imported.failed} unread=${imported.unread}")
                    assertTrue(imported.entries.map { it.origin }.containsAll(batch))
                    assertTrue(imported.unread.isEmpty())
                    val onDisk = Catalog(context,Vault(context))
                    onDisk.load()
                    assertTrue(onDisk.sites().map { it.hash } == source.sites().map { it.hash })
                    if (imported.entries.any { repo -> repo.sites.any { it.directApi.isNotEmpty() } })
                        assertTrue(imported.preferred(null)?.directApi?.isNotEmpty() == true)
                }
                for ((i,url) in urls.withIndex()) {
                    var phase = "import"
                    try {
                        val result = source.import(url)
                        val entry = result.entries.single { it.origin == url }
                        check(entry.sites.isNotEmpty() || entry.lives.isNotEmpty())
                        phase = "refresh"
                        val refreshed = source.refresh(entry)
                        log("input=${i+1} sites=${entry.sites.size} lives=${entry.lives.size} refreshed=${refreshed.sites.size} direct=${entry.sites.count { it.directApi.isNotBlank() }}")
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        failures += i+1
                        log("input=${i+1} phase=$phase error=${e.javaClass.simpleName}" +
                            (if (e is UserProblem) " reason=${e.message?.takeIf { !it.contains('/') }?.take(30)}" else ""))
                    }
                }
                vault.flush()
                val reader = Vault(context)
                val after = Catalog(context,reader)
                after.load()
                log("roundtrip sites=${source.sites().size} restored=${after.sites().size} bytes=${vault.string("repos").toByteArray().size} readError=${reader.errors.value.isNotEmpty()}")
                assertTrue(reader.errors.value.isEmpty())
                assertTrue(source.sites().map { it.hash } == after.sites().map { it.hash })
                log("reopened=${after.entries.value.size} sites=${after.sites().size} failures=${failures.size}")
                assertTrue("Failed inputs $failures",failures.isEmpty())
                assertTrue(urls.all { url -> after.entries.value.any { it.origin == url } })
            } finally {
                vault.flush()
                scratch.deleteRecursively()
            }
        }
    }
}
