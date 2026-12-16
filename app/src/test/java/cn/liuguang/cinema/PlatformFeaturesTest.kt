package cn.liuguang.cinema

import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.data.UserProblem
import org.junit.Assert.*
import org.junit.Test

class PlatformFeaturesTest {
    @Test fun roiFollowsTheRotatedFrame() {
        val r = ClipRegion(.3f,.7f,.1f,.2f)
        assertEquals("250,200-450,400=-6",r.offsetRects(1000,500,0))
        assertEquals("300,500-400,900=-6",r.offsetRects(1000,500,90))
        assertEquals("50,600-250,800=-6",r.offsetRects(1000,500,180))
        assertEquals("100,100-200,500=-6",r.offsetRects(1000,500,270))
        assertEquals("0,0-250,390=-6",ClipRegion(0f,0f).offsetRects(1000,500,0))
        assertThrows(IllegalArgumentException::class.java) { ClipRegion(Float.NaN,0f) }
    }
    private val he = """{"Metadata":{"Version":1},"Pattern":[
        {"Event":{"Type":"continuous","RelativeTime":200,"Duration":300,"Parameters":{"Intensity":80,"Frequency":55,
        "Curve":[{"Time":0,"Intensity":0,"Frequency":0},{"Time":150,"Intensity":1,"Frequency":70},
        {"Time":300,"Intensity":0,"Frequency":-80}]}}},
        {"Event":{"Type":"transient","RelativeTime":605,"Parameters":{"Intensity":30,"Frequency":18}}}]}"""
    @Test fun hapticCurvesUseMediaTimeAndClampSharpness() {
        val t = HapticScore.read(he)
        assertEquals(0,t.next(200))
        assertEquals(1,t.next(201))
        assertEquals(2,t.next(606))
        val cue = t.cues.first()
        assertEquals(100,cue.length(3f))
        assertEquals(600,cue.length(.5f))
        assertEquals(.4f,cue.sample(75f).amplitude,.001f)
        assertEquals(1f,cue.sample(150f).sharpness,.001f)
        assertEquals(0f,cue.sample(300f).sharpness,.001f)
    }
    @Test fun overlappingAndInvalidEventsAreRejected() {
        for (invalid in listOf(he.replace("605","490"),he.replace("300","-1"),
            he.replace("transient","unknown"),he.replace("55","130"),he.replace("150","301"),he.replace("Version\":1","Version\":2"))) {
            assertThrows(UserProblem::class.java) { HapticScore.read(invalid) }
        }
    }
}
