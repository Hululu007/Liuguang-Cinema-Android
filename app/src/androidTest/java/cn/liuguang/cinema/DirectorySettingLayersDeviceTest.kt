package cn.liuguang.cinema

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryOptions
import cn.liuguang.cinema.catalog.DirectorySettings
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Vault
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Temporary local Keystore-backed preferences only. No repository or account
 * is loaded from the installation. No component or network operation runs. */
class DirectorySettingLayersDeviceTest {
    private fun changes(vararg items: Pair<String,Any?>, clear: Boolean = false) =
        requireNotNull(DirectoryOptions.Edits().apply { record("settings",clear,mapOf(*items)) }.changes())

    @Test fun sharedTechnicalOptionsSurviveGrantChangesWithoutSharingPrivateProfiles() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val directory = Files.createTempDirectory(app.cacheDir.toPath(),"qa-settings-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = directory
        }
        try {
            runBlocking {
                val store = Vault(local)
                val site = Site("local","options","选项",3,"csp_SettingsSample","https://example.invalid/sample.jar")
                val component = site.componentId
                val digest = "a".repeat(64)
                val record = DirectorySettings.key(component)
                var active = true
                fun session(owner: String, save: Boolean = true, vault: Vault = store) =
                    DirectorySettings(vault,component,digest,owner,save) { active }
                fun values(reader: DirectorySettings) = DirectoryOptions.restore(reader.read())["settings"].orEmpty()
                val initial = session("")
                val linked = session("linked")
                val shared = session("shared")
                val reader = session("separate",false)
                assertNotEquals(initial.scope,linked.scope)
                assertNotEquals(linked.scope,shared.scope)
                try {
                    store.put(component,digest)
                    val v1 = DirectoryOptions.merge("{}",changes("parallel" to 2,"custom" to "原有"))
                    store.put(record,JSONObject().put(initial.scope,JSONObject(v1)))
                    assertTrue(values(linked).isEmpty())
                    assertFalse(initial.save(changes("parallel" to 2)))
                    assertTrue(initial.save(changes("parallel" to 4,"cachePath" to "/local/demo","mode" to "auto")))
                    assertEquals(mapOf("parallel" to 4,"mode" to "auto"),values(reader))
                    assertEquals("/local/demo",values(initial)["cachePath"])
                    assertTrue(runCatching { reader.save(changes("parallel" to 5)) }.exceptionOrNull() is UserProblem)
                    val first = async { linked.save(changes("prefetchCount" to 8)) }
                    val other = async { shared.save(changes("parallel" to 6,"layout" to "grid")) }
                    assertTrue(awaitAll(first,other).all { it })
                    assertEquals(6,values(initial)["parallel"])
                    assertEquals(8,values(shared)["prefetchCount"])
                    assertEquals("grid",values(linked)["layout"])
                    assertFalse(values(shared).containsKey("cachePath"))
                    store.put("bili.session","official")
                    assertFalse(linked.save(changes("mode" to "official")))
                    assertEquals("auto",values(reader)["mode"])
                    store.flush()
                    assertEquals(values(reader),values(session("new",false,Vault(local))))
                    active = false
                    assertTrue(runCatching { reader.read() }.exceptionOrNull() is UserProblem)
                    assertTrue(runCatching { linked.save(changes("parallel" to 7)) }.exceptionOrNull() is UserProblem)
                    active = true
                    store.put("private",true)
                    assertTrue(runCatching { initial.read() }.exceptionOrNull() is UserProblem)
                    store.put("private",false)
                    assertTrue(linked.save(changes(clear=true)))
                    assertEquals(mapOf("custom" to "原有","cachePath" to "/local/demo"),values(initial))
                    assertTrue(values(reader).isEmpty())
                    assertFalse(linked.save(changes(clear=true)))
                    // A different scope is at its namespace budget. Reject the
                    // whole shared publication without losing the v1 options.
                    val full = DirectoryOptions.merge("{}",changes(*(0 until 256).map { "custom$it" to it }.toTypedArray()))
                    store.put(record,JSONObject().put(initial.scope,JSONObject(full)))
                    val original = store.string(record)
                    assertTrue(runCatching { shared.save(changes("parallel" to 8)) }.exceptionOrNull() is UserProblem)
                    assertEquals(original,store.string(record))
                    assertEquals(256,values(initial).size)
                    assertTrue(values(reader).isEmpty())
                    store.put(component,"b".repeat(64))
                    assertTrue(runCatching { initial.read() }.exceptionOrNull() is UserProblem)
                    assertTrue(runCatching { initial.save(changes("parallel" to 8)) }.exceptionOrNull() is UserProblem)
                } finally { store.flush() }
            }
        } finally {
            check(directory.canonicalFile.parentFile == app.cacheDir.canonicalFile && directory.name.startsWith("qa-settings-"))
            check(directory.deleteRecursively())
        }
    }
}
