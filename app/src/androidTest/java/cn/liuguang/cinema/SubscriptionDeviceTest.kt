package cn.liuguang.cinema

import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in fetch of subscription documents only. No catalog calls, component preparation
 * or writes to the device library. Never log names or addresses. */
class SubscriptionDeviceTest {
    @Test fun publicManifest() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("subscriptionQa")=="1")
        check(BuildConfig.DEBUG && InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".inventoryqa.debug"))
        val root = requireNotNull(args.getString("manifest"))
        check(root.web())
        runBlocking {
            val result = SubscriptionBranches.read(listOf(root),null,"",emptyMap()) { url,_,timeout ->
                RepositoryTransport.fetchImport(url,true,timeout)
            }
            val entries = result.entries
            val stats = "QA manifest groups=${entries.size} skipped=${result.failed} backups=${entries.count { it.backup.isNotEmpty() }}" +
                " sites=${entries.sumOf { it.sites.size }} lives=${entries.sumOf { it.lives.size }} uz=${entries.sumOf { it.uzModules.size }}"
            if (args.getString("uz")=="1") check(entries.single().let { it.uzModules.isNotEmpty() && it.sites.isNotEmpty() && it.lives.isNotEmpty() })
            else check(entries.size > 1 && entries.all { it.nested })
            InstrumentationRegistry.getInstrumentation().sendStatus(0,android.os.Bundle().apply { putString("summary",stats) })
        }
    }
}
