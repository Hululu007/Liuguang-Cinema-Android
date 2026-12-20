package cn.liuguang.cinema.catalog

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import org.junit.Assert.*
import org.junit.Test

/** Use the actual component context and Android SharedPreferences editor.
 * The test only touches the isolated in-memory preference facade. */
class DirectoryPreferenceDeviceTest {
    @Test fun unchangedSnapshotsAndExplicitDeletesStayDistinct() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val worker = DirectoryContext(app,false)
        val initial = DirectoryOptions.Edits().apply {
            record("settings",false,mapOf("threads" to 4,"fast" to true,"sources" to setOf("uc","ali")))
        }
        worker.restoreSettings(DirectoryOptions.merge("{}",requireNotNull(initial.changes())))
        val prefs = worker.getSharedPreferences("settings",Context.MODE_PRIVATE)
        val changes = DirectoryOptions.Edits()
        worker.editSettings(changes)
        try {
            assertTrue(prefs.edit().putInt("threads",4).putBoolean("fast",true)
                .putStringSet("sources",setOf("ali","uc")).commit())
            assertNull(changes.changes())
            prefs.edit().putInt("threads",4).putBoolean("fast",true).putString("mode","auto").apply()
            // The other worker changed two fields and added one key while this
            // form was open. A deliberate delete is valid even if absent here.
            val newer = DirectoryOptions.Edits().apply {
                record("settings",false,mapOf("threads" to 8,"fast" to false,"preload" to 5))
            }
            val host = DirectoryOptions.merge("{}",requireNotNull(newer.changes()))
            prefs.edit().remove("preload").apply()
            val merged = DirectoryOptions.merge(host,requireNotNull(changes.changes()))
            assertEquals(mapOf("threads" to 8,"fast" to false,"mode" to "auto"),
                DirectoryOptions.restore(merged)["settings"])
            prefs.edit().clear().putInt("threads",4).apply()
            val cleared = DirectoryOptions.merge(merged,requireNotNull(changes.changes()))
            assertEquals(mapOf("threads" to 4),DirectoryOptions.restore(cleared)["settings"])
            assertEquals(4,prefs.getInt("threads",-1))
            assertFalse(prefs.contains("fast"))
        } finally {
            worker.editSettings(null)
        }
    }
}
