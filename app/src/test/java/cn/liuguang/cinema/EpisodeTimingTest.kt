package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.EpisodeTiming
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeTimingTest {
    @Test fun independentSwitchesAndOpeningSceneMatchDesktopClock() {
        val plan=EpisodeTiming(intro=90_000,tail=45_000,opening=12_000,keepOpening=true)
        assertEquals(0L,plan.introTarget(11999,150000))
        assertEquals(90000L,plan.introTarget(12000,150000))
        assertEquals(90000L,plan.introTarget(89249,150000))
        assertEquals(0L,plan.introTarget(89250,150000))
        assertEquals(0L,plan.copy(introOn=false).start(150000))
        assertEquals(105000L,plan.copy(introOn=false).credits(150000))
        assertEquals(0L,plan.copy(outroOn=false).credits(150000))
        assertEquals(0L,plan.copy(enabled=false).start(150000))
        assertEquals(0L,plan.copy(enabled=false).credits(150000))
    }
    @Test fun variableLengthsAndCreditsWithABonusDoNotPrematurelyComplete() {
        val timing=EpisodeTiming(percentage=90.0,ending=9000L,keepEnding=true)
        assertEquals(90000L,timing.credits(100000))
        assertEquals(108000L,timing.credits(120000))
        assertEquals(91000L,timing.bonusStart(100000))
        assertEquals(0L,timing.credits(60000))
        assertFalse(timing.completed(97000,100000))
        assertTrue(timing.completed(99200,100000))
        assertTrue(timing.copy(keepEnding=false).completed(90000,100000))
        assertFalse(timing.copy(keepEnding=false).completed(88999,100000))
        assertFalse(timing.copy(outroOn=false).completed(90000,100000))
        assertFalse(Resume.read(Resume(position=98000,duration=100000,completed=false).json()).finished)
        assertTrue(Resume.read(Resume(position=90000,duration=100000,completed=true).json()).finished)
    }
    @Test fun readsExistingTimingAndHonorsNormalizedShowScope() {
        val v=EpisodeTiming.fromJson(JSONObject("""{"intro":87000,"tail":52000}"""),true,true)
        assertEquals(EpisodeTiming(87000,52000,own=true),v)
        val adjusted=v.copy(opening=12000,ending=10000,keepOpening=true,keepEnding=true,introOn=false)
        assertEquals(adjusted,EpisodeTiming.fromJson(adjusted.json(),true,true))
        val first=Film("source","share1","云 朵",year="2025")
        assertEquals(EpisodeTiming.keyFor(first),EpisodeTiming.keyFor(first.copy(site="other",id="new",name="云朵")))
        assertNotEquals(EpisodeTiming.keyFor(first),EpisodeTiming.keyFor(first.copy(year="1990")))
        assertNotEquals(EpisodeTiming.keyFor(first),EpisodeTiming.keyFor(first.copy(name="云朵 第二季")))
    }
    @Test fun parseClocksAndRejectAmbiguousValues() {
        assertEquals(90000L,EpisodeTiming.parseTime("90"))
        assertEquals(90500L,EpisodeTiming.parseTime("01：30.5"))
        assertEquals(3661000L,EpisodeTiming.parseTime("1:01:01"))
        assertEquals(21600000L,EpisodeTiming.parseTime("360:00"))
        for (v in listOf("-2","1:60","NaN","1:90:05","360:01","2e3","60:")) assertNull(EpisodeTiming.parseTime(v))
    }
}
