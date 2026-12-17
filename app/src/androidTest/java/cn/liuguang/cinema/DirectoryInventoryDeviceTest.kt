package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in static inventory of a private fixture list. Does not grant, load, query or run code. */
class DirectoryInventoryDeviceTest {
    @Test fun inspect() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("inspectSources") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        check(BuildConfig.DEBUG && Build.HARDWARE == "ranchu" && app.packageName.endsWith(".debug"))
        val input = File(app.cacheDir,"qa-configs.txt")
        val urls = try { input.readLines().map(String::trim).filter(String::isNotEmpty) } finally { input.delete() }
        check(urls.size in 1..12 && urls.all { it.web() })
        val scratch = File(app.cacheDir,"inventory-" + System.nanoTime())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        fun log(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
        val dns = Net.lookup.provider
        try {
            args.getString("dns")?.let { Net.lookup.configure(it) }
            runBlocking {
                val vault = Vault(context)
                val source = Catalog(context,vault)
                val batch = source.importAddresses(urls)
                log("repos=${batch.entries.size} failed=${batch.failed} raw=${batch.entries.sumOf { it.sites.size }}")
                val unique = mutableSetOf<String>()
                for (repo in batch.entries) {
                    val index = urls.indexOf(repo.origin)+1
                    val sites = repo.sites
                    val direct = sites.count { it.directApi.isNotEmpty() }
                    val dynamic = sites.filter { it.isSpider && it.directApi.isEmpty() }
                    val scripts = sites.count { it.api.endsWith(".js") || it.api.endsWith(".py") }
                    val groups = dynamic.groupBy { it.jar }
                    val proto = groups.keys.groupingBy { when {
                        it.startsWith("https://") -> "https"
                        it.startsWith("http://") -> "http"
                        it.isBlank() -> "missing"
                        else -> "other"
                    }}.eachCount()
                    unique.addAll(groups.keys)
                    val hash = groups.keys.count { it.contains(";md5;",true) || it.contains(";sha256;",true) }
                    val native = dynamic.count { it.api.matches(Regex("csp_[A-Za-z0-9_]{1,120}")) }
                    log("input=$index all=${sites.size} direct=$direct csp=$native/${dynamic.size} scripts=$scripts groups=$proto pinned=$hash")
                }
                log("unique=${unique.size}, authorized=${source.sites().count { source.authorized(it) }}")
                vault.flush()
            }
        } finally {
            Net.lookup.configure(dns)
            scratch.deleteRecursively()
        }
    }
}
