package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Private, opt-in, isolated read-only sample. No URL, title, extension, digest or external exception logging.
 * Executes only separately supplied, digest-pinned local files and only by explicit opt-in. */
class DirectorySamplesDeviceTest {
    @Test fun samples() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("samples") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        check(BuildConfig.DEBUG && Build.HARDWARE == "ranchu" && app.packageName.endsWith(".debug"))
        val input = File(app.cacheDir,"qa-configs.txt")
        val urls = try { input.readLines().map(String::trim).filter(String::isNotEmpty) } finally { input.delete() }
        val dir = File(app.cacheDir,"qa-directory-input")
        val checks = File(dir,"checks").readLines()
        check(urls.size in 1..12 && urls.all { it.web() } && checks.size == urls.size)
        val scratch = File(app.cacheDir,if (args.getString("archived") == "1") "qa-directory-archive" else "qa-directory-sample")
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        fun log(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
        val dns = Net.lookup.provider
        val execute = args.getString("trustedRead") == "1"
        val selected = args.getString("input")?.toIntOrNull()
        try {
            args.getString("dns")?.let { Net.lookup.configure(it) }
            runBlocking {
                val vault = Vault(context)
                val source = Catalog(context,vault)
                source.load()
                val archived = args.getString("archived") == "1"
                check(!execute || archived)
                if (archived) {
                    for ((index,url) in urls.withIndex()) {
                        if (selected != null && selected != index+1) continue
                        source.import(url,File(dir,"config${index+1}").readText())
                    }
                } else if (urls.any { link -> source.entries.value.none { it.origin == link } } || args.getString("refreshSamples") == "1")
                    source.importAddresses(urls)
                for ((n,url) in urls.withIndex()) {
                    if (selected != null && selected != n+1) continue
                    val local = File(dir,(n+1).toString()).readBytes()
                    val hash = local.sha256()
                    check(hash == checks[n].trim())
                    val repo = source.entries.value.firstOrNull { it.origin == url }
                    if (repo == null) { log("sample=${n+1} missing"); continue }
                    val dynamic = repo.sites.filter { it.isSpider && !it.builtIn }
                    val site = dynamic.firstOrNull() ?: continue
                    val address = site.jar.substringBefore(';')
                    val digest = site.jar.substringAfterLast(';',"")
                    val md5 = MessageDigest.getInstance("MD5").digest(local).hex()
                    val pinned = digest.equals(md5,true) || digest.equals(hash,true)
                    var remote = "-"
                    if (args.getString("staticFetch") == "1") {
                        try {
                            val bytes = Net.read(address,mapOf("User-Agent" to "okhttp/4.12.0"),32*1024*1024,publicOnly=true).bytes
                            val encoded = MessageDigest.getInstance("MD5").digest(bytes).hex()
                            val declared = encoded.equals(digest,true) || bytes.sha256().equals(digest,true)
                            remote = "received=${bytes.size} zip=${bytes.take(2) == listOf<Byte>(80,75)} pinned=$declared same=${hash == bytes.sha256()}"
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { remote = "request-${e.javaClass.simpleName}" }
                    }
                    log("sample=${n+1} local-pinned=$pinned candidates=${dynamic.size} $remote")
                    if (!execute) continue
                    // Never use a stale or changed file to authorize a production subscription.
                    if (!pinned) { log("sample=${n+1} local-revision-mismatch"); continue }
                    val digestRead = source.review(site,local)
                    check(digestRead == hash)
                    source.trust(site,hash)
                    check(dynamic.filter { it.jar == site.jar }.all { source.authorized(it) })
                    val max = args.getString("perRepo")?.toIntOrNull()?.coerceIn(1,6) ?: 1
                    val from = args.getString("offset")?.toIntOrNull() ?: 0
                    for ((pos, candidate) in dynamic.withIndex().drop(from).take(max)) {
                        if (candidate.jar != site.jar) continue
                        var phase = "home"
                        try {
                            val home = source.query(candidate,CatalogRequest("home"))
                            val sample = home.films.firstOrNull()
                            log("sample=${n+1} position=$pos categories=${home.categories.size} home=${home.films.size}")
                            if (args.getString("deep") != "1") continue
                            phase = "category"
                            val film = sample ?: home.categories.firstOrNull()?.let {
                                source.query(candidate,CatalogRequest("category",it.id)).films.firstOrNull()
                            }
                            if (film != null) {
                                phase = "detail"
                                val details = source.query(candidate,CatalogRequest("detail",film.id))
                                log("sample=${n+1} position=$pos detail=${details.films.size} episodes=${details.films.sumOf { f -> f.lines.sumOf { it.episodes.size } }}")
                            }
                            if (candidate.searchable) {
                                phase = "search"
                                val matches = source.query(candidate,CatalogRequest("search","三体"))
                                log("sample=${n+1} position=$pos search=${matches.films.size}")
                            }
                        } catch (e: TimeoutCancellationException) { log("sample=${n+1} position=$pos $phase timeout") }
                        catch (e: CancellationException) { throw e }
                        catch (error: Exception) {
                            val reason = (error as? UserProblem)?.message?.takeIf { it.matches(Regex("[\\p{IsHan} A-Za-z0-9，。·（）]{1,50}")) }.orEmpty()
                            log("sample=${n+1} position=$pos $phase ${error.javaClass.simpleName} $reason")
                        }
                    }
                    source.revoke(site)
                }
                vault.flush()
            }
        } finally {
            Net.lookup.configure(dns)
            dir.deleteRecursively()
            if (args.getString("keepCache") != "1") scratch.deleteRecursively()
        }
    }
}
