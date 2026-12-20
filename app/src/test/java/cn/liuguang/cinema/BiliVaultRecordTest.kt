package cn.liuguang.cinema

import cn.liuguang.cinema.data.BiliVaultRecord
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BiliVaultRecordTest {
    private val legacy = mapOf(
        "bili.profile" to """{"id":11,"name":"fixture"}""",
        "bili.session" to "fixture-session",
        "bili.sync" to """{"read":true,"history":true}"""
    )

    @Test fun onlyAnAbsentRecordReadsTheLegacyFields() {
        val old = BiliVaultRecord.read("",legacy::getValue)
        val restored = BiliVaultRecord.read(old.encode()) { error("unexpected legacy lookup") }
        assertEquals(legacy.getValue("bili.profile"),restored.profile)
        assertEquals(legacy.getValue("bili.session"),restored.session)
        assertEquals(legacy.getValue("bili.sync"),restored.sync)
        assertFalse(restored.toString().contains("fixture-session"))
    }

    @Test fun logoutAndPartialRecordsNeverRestoreAnOlderLogin() {
        val blank = BiliVaultRecord.read(BiliVaultRecord().encode(),legacy::getValue)
        assertTrue(blank.profile.isEmpty() && blank.session.isEmpty() && blank.sync.isEmpty())
        val saved = BiliVaultRecord.read("",legacy::getValue)
        for (key in BiliVaultRecord.fields) {
            val partial = JSONObject(saved.encode()).apply { remove(key) }
            assertTrue(runCatching { BiliVaultRecord.read(partial.toString(),legacy::getValue) }.isFailure)
            partial.put(key,JSONObject.NULL)
            assertTrue(runCatching { BiliVaultRecord.read(partial.toString(),legacy::getValue) }.isFailure)
        }
    }

    @Test fun profileRefreshRetainsOnlyTheSameIdentityAndSessionPermissions() {
        val old = BiliVaultRecord.read("",legacy::getValue)
        val cosmetic = old.withField("bili.profile","""{"id":11,"name":"new"}""")
        assertFalse(cosmetic.changedOwner(old))
        assertEquals(old.sync,cosmetic.sync)
        val corrected = cosmetic.withField("bili.profile","""{"id":22}""")
        assertTrue(corrected.changedOwner(cosmetic))
        assertTrue(corrected.sync.isEmpty())
        assertTrue(old.withField("bili.session","replacement").sync.isEmpty())
        assertTrue(old.withField("bili.session","").sync.isEmpty())
        assertEquals(old.sync,old.withField("bili.session",old.session).sync)
    }
}
