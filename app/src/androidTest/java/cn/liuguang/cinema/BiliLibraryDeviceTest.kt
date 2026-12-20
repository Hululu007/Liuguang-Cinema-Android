package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Never attach a real account to the app UI, shared storage or a repository.
 * Signed-in mode copies only the current read session into a disposable vault. */
class BiliLibraryDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()

    private fun report(message: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA biliLibrary $message\n") })
    }

    private fun isolated(block: suspend (Vault,ContextWrapper) -> Unit) {
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val root = Files.createTempDirectory(app.cacheDir.toPath(),"qa-bili-library-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
        }
        try {
            runBlocking {
                val temporary = Vault(local)
                try { block(temporary,local) }
                finally {
                    temporary.put("bili.session",null)
                    temporary.put("bili.profile",null)
                    temporary.flush()
                }
            }
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile && root.name.startsWith("qa-bili-library-"))
            check(root.deleteRecursively())
        }
    }

    @Test fun localConsentLifecycle() = isolated { store,context ->
        val profile = BiliClient.Profile(42,"test")
        val library = store.biliLibrary
        val proof = "b".repeat(32)
        BiliClient.saveLogin(store,LoginStep.Bili(profile,"local-test",proof))
        val initial = library.settings()
        check(initial.read && initial.canWrite && !initial.history && initial.folder == 0L)
        val before = library.generation.value
        library.configure(before,true,23,true)
        val expected = library.settings()
        check(expected.history && expected.folder == 23L)
        check(runCatching { library.configure(before,true,24,true) }.isFailure)
        check(proof in store.linkSensitiveValues())
        store.flush()
        check(Vault(context).biliLibrary.settings() == expected)
        store.put("private",true)
        check(library.settings() == BiliLibraryProtocol.Settings())
        check(runCatching { library.configure(library.generation.value,true,23,true) }.isFailure)
        store.put("private",false)
        check(library.settings() == expected)
        library.configure(library.generation.value,false,0,false)
        check(!library.settings().read && !library.settings().history)
        BiliClient.saveLogin(store,LoginStep.Bili(profile.copy(id=43),"changed"))
        check(library.settings().read && !library.settings().canWrite && !library.settings().history)
        check(runCatching { library.configure(library.generation.value,true,23,true) }.isFailure)
        check(proof !in store.linkSensitiveValues())
        store.put("bili.session",null)
        store.flush()
        check(store.string("bili.sync").isEmpty() && !Vault(context).biliLibrary.settings().read)
        check(store.historyChanges.value==0L && store.syncChanges.value==0L)
        report("localConsent=true privateMode=true sessionChange=true revoke=true")
    }

    @Test fun accountReadOnly() {
        assumeTrue(args.getString("biliLibraryRead") == "1")
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val original = CinemaData.localVault(app)
        assumeTrue(!original.flag("private") && original.biliLibrary.settings().read)
        val expected = original.biliLibrary.generation.value
        val user = BiliClient.profile(original) ?: throw AssertionError("Bili profile unavailable")
        var stage = "account"
        fun valid() = original.biliLibrary.generation.value == expected && !original.flag("private") &&
            BiliClient.profile(original)?.id == user.id
        try {
            isolated { store,_ ->
                withTimeout(85_000L) {
                    synchronized(original) {
                        check(valid())
                        store.put("bili.profile",BiliClient.profileJson(BiliClient.Profile(user.id,"QA")))
                        store.put("bili.session",original.string("bili.session"))
                    }
                    val library = store.biliLibrary
                    check(!library.settings().canWrite && !library.settings().history && library.settings().folder == 0L)
                    val watcher = launch {
                        original.biliLibrary.generation.first { it != expected }
                        library.invalidate()
                    }
                    try {
                        for (recent in listOf(false,true)) {
                            check(valid())
                            val key = if (recent) "history" else "favorites"
                            stage = key
                            library.load(recent)
                            store.libraryRevision.first { !library.shelf(recent).loading }
                            val shelf = library.shelf(recent)
                            check(valid() && shelf.error.isBlank() && shelf.page == 1)
                            val rows = shelf.rows.values
                            val incoming = library.merged(recent)
                            check(incoming.size == rows.size && incoming.all { it.site == "bili" })
                            val base = original.bookmarked(key).filter { it.site == "bili" }
                            val merged = BiliLibraryProtocol.merge(base,rows) { original.progressIndex().updated(it.identity) }
                            val duplicates = merged.size - merged.map { it.identity }.distinct().size
                            val conflicts = rows.groupBy { it.aid }.count { (aid,items) ->
                                aid>0 && items.filter { it.film.id.startsWith("BV") }.map { it.film.id }.distinct().size>1
                            }
                            val overlap = base.size + rows.size - merged.size
                            check(valid() && store.bookmarked(key).isEmpty() && store.string("progress").isEmpty())
                            if (!recent) report("folders=${shelf.folders.size}")
                            report("list=$key cloud=${rows.size} local=${base.size} merged=${merged.size} overlap=$overlap duplicates=$duplicates conflicts=$conflicts")
                            check(duplicates == 0 && conflicts == 0)
                        }
                        check(valid() && store.syncChanges.value==0L && store.historyChanges.value==0L)
                        store.put("private",true)
                        check(library.shelf(true).rows.isEmpty() && library.shelf(false).rows.isEmpty())
                        report("readOnly=true isolated=true")
                    } finally { watcher.cancelAndJoin() }
                }
            }
        } catch (_: Exception) { throw AssertionError("Bili read unavailable stage=$stage") }
    }
}
