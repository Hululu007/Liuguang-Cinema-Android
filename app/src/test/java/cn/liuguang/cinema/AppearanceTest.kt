package cn.liuguang.cinema

import cn.liuguang.cinema.data.Appearance
import cn.liuguang.cinema.data.TextSizes
import cn.liuguang.cinema.link.PortableLibrary
import cn.liuguang.cinema.player.DanmakuStyle
import cn.liuguang.cinema.ui.railFraction
import cn.liuguang.cinema.ui.railNumber
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppearanceTest {
    @Test fun eachSystemModeHasItsOwnSelectionAndFallback() {
        for (a in Appearance.lightKeys) for (b in Appearance.darkKeys) {
            assertEquals(a,Appearance.resolve("system",a,b,false))
            assertEquals(b,Appearance.resolve("system",a,b,true))
            assertEquals(a,Appearance.resolve(a,"","",true))
            assertEquals(b,Appearance.resolve(b,"","",false))
            assertEquals(a,Appearance.resolve("system",a,"broken",false))
            assertEquals(b,Appearance.resolve("unknown","broken",b,true))
        }
        assertEquals("classicDark",Appearance.resolve("system","summerLight","summerLight",true))
        assertEquals("classicLight",Appearance.resolve("system","summerNight","summerNight",false))
    }

    @Test fun continuousValuesSurviveBackupIncludingLegacySettings() {
        fun read(settings: Map<String,String>) = PortableLibrary.decode(JSONObject()
            .put("schema",1).put("settings",JSONObject(settings)).put("rows",org.json.JSONArray()).toString())
        val current = mapOf(Appearance.LIGHT to "summerLight",Appearance.DARK to "summerNight",
            "scale" to "1.1537","subSize" to "21.437","danmakuSize" to "26.05","danmakuAlpha" to "178","dm.advance" to "-159")
        assertEquals(current, read(current).choices)
        val before = mapOf("theme" to "system","subSize" to "19","danmakuSize" to "21","danmakuAlpha" to "224","dm.advance" to "500")
        assertEquals(before,read(before).choices)
        for ((name,value) in mapOf(Appearance.LIGHT to "classicDark",Appearance.DARK to "system",
            "scale" to "NaN","subSize" to "30.05","danmakuSize" to "Infinity","danmakuAlpha" to "49","dm.advance" to "-15001")) {
            assertThrows(IllegalArgumentException::class.java) { read(mapOf(name to value)) }
        }
        val style = DanmakuStyle.read { current[it].orEmpty() }
        assertEquals(26.05f,style.size,0f)
        assertEquals(-159,style.advanceMs)
        assertEquals(178,style.alpha)
        assertEquals(1f,TextSizes.scale("NaN"),0f)
        assertEquals(19f,TextSizes.subtitle("Infinity"),0f)
        for (compact in listOf(false,true)) for (pip in listOf(false,true)) {
            assertTrue(TextSizes.subtitle("24.3",compact,pip) > TextSizes.subtitle("24.2",compact,pip))
        }
    }

    @Test fun concurrentSliderChangesDoNotResetUntouchedSettings() {
        val original = DanmakuStyle()
        val result = original.copy(size=24.37f).changesFrom(original) +
            original.copy(opacity=.66347f).changesFrom(original) +
            original.copy(advanceMs=-1234).changesFrom(original)
        assertEquals(mapOf("dm.size" to 24.37f,"dm.opacity" to .66347f,"dm.advanceMs" to -1234),result)
    }

    @Test fun sliderCoverageAndNumbersStayStableAtEdgesAndZero() {
        assertEquals(0f,railFraction(Float.NaN,0f..1f),0f)
        assertEquals(0f,railFraction(-15f,1f..1f),0f)
        assertEquals(.5f,railFraction(0f,-15000f..15000f),0f)
        assertEquals(1f,railFraction(102f,20f..100f),0f)
        assertEquals("-0.125",railNumber(-.125f,3))
        assertEquals("0",railNumber(-.001f))
        assertEquals("101.25",railNumber(101.25f))
        assertEquals("26.1",railNumber(26.1f))
        assertEquals("30",railNumber(29.9999f))
    }
}
