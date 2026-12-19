package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.player.DanmakuStyle
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PreferenceInteropTest {
    private val sample = checkNotNull(javaClass.getResourceAsStream("/preferences-v2.txt"))
        .bufferedReader().useLines { lines -> lines.associate { it.substringBefore('=') to it.substringAfter('=') } }

    @Test fun everyKnownKeySurvivesWindowsFormatAndWireValidation() {
        assertEquals(LinkedChoices.keys,sample.keys)
        for ((id,value) in sample) {
            val record=ChoiceRecord(value,12345)
            assertEquals(id,record,ChoiceRecord.decode(JSONObject(record.json().toString())))
            val row=SyncRow(PREFERENCES,id,record.at,value=value)
            assertTrue(id,SyncRow.read(row.json()).valid(PREFERENCES,12400))
            assertFalse(id,row.valid(HISTORY,12400))
            assertFalse(id,row.copy(site="a".repeat(64)).valid(ALL,12400))
            assertTrue(id,row.copy(value=LinkedChoices.RESET).valid(PREFERENCES,12400))
        }
        val style=DanmakuStyle.read { sample[it].orEmpty() }
        assertEquals(.671238f,style.opacity,.0000001f)
        assertEquals(.395f,style.coverage,0f)
        assertEquals(-1234,style.advanceMs)
        assertEquals(24.37f,style.size,0f)
        assertEquals(4,style.color)
        assertEquals(0xffffff,style.custom)
        assertEquals(101L,ChoiceRecord.next(100L,100L))
        assertEquals(101L,ChoiceRecord.next(100L,80L))
    }

    @Test fun migrationDoesNotQuantizeNewValuesOrLoseAnyHistoricalAlpha() {
        for (alpha in 51..255) {
            val value=ChoiceRecord.fromLegacy("danmakuAlpha",alpha.toString())
            assertTrue(LinkedChoices.valid("dm.opacity",value))
            assertEquals(alpha.toString(),ChoiceRecord.forLegacy("danmakuAlpha",value))
        }
        assertEquals("0.37",ChoiceRecord.fromLegacy("dm.area","37"))
        assertEquals("dm.advanceMs",ChoiceRecord.key("dm.advance"))
        assertEquals("dm.coverage",ChoiceRecord.key("dm.area"))
        assertEquals("dm.size",ChoiceRecord.key("danmakuSize"))
    }

    @Test fun reorderedEpisodesSurviveRestartsNewerEditsAndReturnToSiteOrder() {
        val name=ChoiceRecord.ORDERS
        val id="a".repeat(64)
        val second="d".repeat(64)
        val line="b".repeat(64)
        val code="c".repeat(64)
        val row=JSONObject().put(line,code)
        val local=JSONObject().put(id,row).put(second,JSONObject())
        val original=WorkChoices(name)
        original.load("") { local.toString() }
        val key="order."+id
        assertEquals(1L,original.snapshot().getValue(key).at)
        original.replace(local.put(id,JSONObject()).toString(),100)
        assertEquals(1L,original.snapshot().getValue("order."+second).at)
        assertFalse(original.apply(key,ChoiceRecord(row.toString(),99)))
        assertTrue(original.apply(key,ChoiceRecord(row.toString(),101)))
        val restored=WorkChoices(name)
        assertEquals(code,JSONObject(restored.load(original.encode()){error("v1 read again")}).getJSONObject(id).getString(line))
        restored.replace(JSONObject().put(second,JSONObject()).toString(),150)
        assertEquals(ChoiceRecord(LinkedChoices.RESET,150),restored.snapshot()[key])
        assertFalse(restored.apply(key,ChoiceRecord(row.toString(),134)))
        assertTrue(restored.apply(key,ChoiceRecord("{}",151)))
        assertFalse(restored.apply(key,ChoiceRecord("{}",151)))
        assertFalse(restored.apply("order."+second,ChoiceRecord(JSONObject().put(line,"$code,$code").toString(),152)))
    }

    @Test fun noUnexpectedFieldsCredentialsPathsOrUnboundedState() {
        val timing=sample.getValue("timing.global")
        val key="timing.show."+"a".repeat(64)
        assertTrue(LinkedChoices.valid(key,timing))
        val timings=WorkChoices(ChoiceRecord.SERIES)
        val local="e".repeat(64)
        timings.load(""){JSONObject().put(local,JSONObject(timing)).toString()}
        assertTrue(timings.snapshot().isEmpty())
        assertTrue(timings.apply(key,ChoiceRecord(timing,12)))
        val restart=WorkChoices(ChoiceRecord.SERIES)
        val saved=JSONObject(restart.load(timings.encode()){error("legacy")})
        assertTrue(saved.has(local))
        assertTrue(saved.has(key.removePrefix("timing.")))
        assertFalse(LinkedChoices.valid(key,JSONObject(timing).put("from",1500).toString()))
        for ((id,value) in listOf(
            "private" to "false", "link.peer" to "foo", "ai.key" to "secret",
            "theme.dark" to "classicLight", "ua" to "~","dm.opacity" to "1e0",
            "dm.size" to "NaN", "dm.area" to "50", "dm.coverage" to "101",
            "dm.provider.fake" to "true","dm.order" to "bilibili,bilibili,dandanplay",
            "dm.aggregate.order" to "renren,iqiyi,tencent", "dm.advanceMs" to "15001",
            "dm.rules" to sample.getValue("dm.rules").replace("样例","cookie=test"),
            "dm.rules" to sample.getValue("dm.rules").replace("样例","https://example.test"),
            "dm.rules" to "{".repeat(6000)+"}".repeat(6000),
            "order."+"x".repeat(64) to "{}",key to JSONObject(timing).put("url","x").toString(),
            key to JSONObject(timing).put("intro","42").toString(),
            key to JSONObject(timing).put("percent",100).toString(),
            key to JSONObject(timing).put("tail",-1).toString(),
            "timing.show.x" to "~"
        )) assertFalse(id,LinkedChoices.valid(id,value))
    }
}
