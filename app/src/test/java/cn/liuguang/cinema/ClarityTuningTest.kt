package cn.liuguang.cinema

import cn.liuguang.cinema.player.ClarityTuning
import org.junit.Assert.*
import org.junit.Test

class ClarityTuningTest {
    @Test fun doNotOverProcessLowRatesOrLargeAndFastFrames() {
        fun level(rate: Int) = ClarityTuning.gain(1280,720,25f,rate)
        assertTrue(level(170_000) < level(900_000))
        assertTrue(level(900_000) < level(4_000_000))
        assertTrue(level(-1) in level(170_000)..level(4_000_000))
        assertTrue(ClarityTuning.gain(720,480,24f,4_000_000) > level(4_000_000))
        assertTrue(ClarityTuning.gain(1080,1920,24f,10_000_000) < level(4_000_000))
        assertEquals(0f,ClarityTuning.gain(1920,1080,60f,0))
        assertEquals(0f,ClarityTuning.gain(2560,1440,25f,0))
        assertEquals(0f,ClarityTuning.gain(0,0,-1f,0))
        assertEquals(0f,ClarityTuning.gain(1920,1080,25f,35_000_000))
    }

    @Test fun onlyFullHdOrSmallerInEitherOrientation() {
        for ((w,h) in listOf(1920 to 1080,1920 to 804,1280 to 720,640 to 480)) {
            assertTrue(ClarityTuning.gain(w,h,30f,0) > 0f)
            assertTrue(ClarityTuning.gain(h,w,30f,0) > 0f)
        }
        for ((w,h) in listOf(1921 to 1080,1920 to 1081,2048 to 858,2560 to 1080,1440 to 1440,3840 to 2160)) {
            assertEquals(0f,ClarityTuning.gain(w,h,30f,0))
            assertEquals(0f,ClarityTuning.gain(h,w,30f,0))
        }
    }

    @Test fun approachTargetWithoutOvershootOrPulsing() {
        assertEquals(1f,ClarityTuning.approach(-1f,1f))
        var value = 1.22f
        for (goal in listOf(.56f,1.04f,.91f,1.22f)) {
            repeat(18) {
                val next = ClarityTuning.approach(value,goal)
                assertTrue(next in minOf(value,goal)..maxOf(value,goal))
                value = next
            }
            assertEquals(goal,value)
        }
        assertEquals(0f,ClarityTuning.approach(value,0f))
    }
}
