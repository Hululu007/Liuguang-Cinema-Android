@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VideoSwitchDeviceTest {
    @Test fun queueHandoverReservesTimeForIndexAndSegmentsAtTheChosenSpeed() {
        val up = AdaptiveVideo.handoverUs(500000,1000000,4000000,0,1f)
        assertTrue(up >= 4_000_000L)
        // The default meter has no first-byte estimate during cold start.
        for (unknown in listOf(Long.MIN_VALUE,androidx.media3.common.C.TIME_UNSET,-1L,199_999L)) {
            assertEquals(up,AdaptiveVideo.handoverUs(500000,1000000,4000000,unknown,1f))
            assertEquals(7_000_000L,AdaptiveVideo.handoverUs(500000,1000000,0,unknown,1f))
        }
        assertTrue(AdaptiveVideo.handoverUs(500000,1000000,900000,0,1f) > up)
        assertTrue(AdaptiveVideo.handoverUs(500000,1000000,4000000,600000,1f) > up)
        assertEquals(up*2,AdaptiveVideo.handoverUs(500000,1000000,4000000,0,2f))
        assertTrue(AdaptiveVideo.handoverUs(1000000,500000,4000000,0,1f) < up)
        assertEquals(10_000_000L,AdaptiveVideo.handoverUs(0,0,0,Long.MAX_VALUE,1f))
    }

    @Test fun mergedVideoKeepsAlreadySelectedChunks() {
        val source = androidx.media3.common.Format.Builder().setId("lgv3").setWidth(1280).setHeight(720)
            .setCodecs("avc1.640028").setAverageBitrate(1_000_000).build()
        val group = source.buildUpon().setId("0:lgv3").build()
        assertTrue(AdaptiveVideo.sameRendition(group,source))
        assertFalse(AdaptiveVideo.sameRendition(group,source.buildUpon().setId("lgv4").build()))
        assertFalse(AdaptiveVideo.sameRendition(group,source.buildUpon().setAverageBitrate(2_000_000).build()))
        assertFalse(AdaptiveVideo.sameRendition(group,source.buildUpon().setHeight(480).build()))
    }

    @Test fun failedRenditionsReportOncePerRequestAndRespectTeardown() = runBlocking(Dispatchers.Main) {
        val switches = VideoSwitch()
        val rejected = mutableListOf<Boolean>()
        switches.open { rejected += it }
        val first = requireNotNull(switches.control.request)
        first.rejected.run()
        first.rejected.run()
        yield()
        assertEquals(listOf(true),rejected)
        requireNotNull(switches.control.request).rejected.run()
        yield()
        assertEquals(listOf(true,true),rejected)
        switches.pinIndexed("lgv1")
        assertTrue(switches.manual)
        val initial = requireNotNull(switches.control.request)
        assertTrue(initial.matches("0:lgv1"))
        assertTrue(initial.matches("lgv1"))
        assertFalse(initial.matches("1:lgv1"))
        assertFalse(initial.matches("0:lgv11"))
        first.rejected.run()
        requireNotNull(switches.control.request).rejected.run()
        yield()
        assertFalse(switches.manual)
        assertEquals(listOf(true,true,false),rejected)
        requireNotNull(switches.control.request).rejected.run()
        switches.clear()
        yield()
        assertEquals(3,rejected.size)
        assertNull(switches.control.request)
    }
}
