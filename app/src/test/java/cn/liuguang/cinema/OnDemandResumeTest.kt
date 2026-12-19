package cn.liuguang.cinema

import androidx.media3.common.C
import cn.liuguang.cinema.player.OnDemandResume
import org.junit.Assert.assertEquals
import org.junit.Test

class OnDemandResumeTest {
    @Test fun vodMarksAreMillisecondsAndCannotEscapeDuration() {
        fun position(ms: Long, duration: Long = 39_000_000L) =
            OnDemandResume.selectPosition(ms,duration,seekable=true,dynamic=false)
        assertEquals(38_000_000L,position(38_000L))
        assertEquals(38_000_000L,position(38_000L,C.TIME_UNSET))
        for (invalid in listOf(-1L,0L,39_000L,Long.MAX_VALUE))
            assertEquals(C.TIME_UNSET,position(invalid))
    }

    @Test fun liveAndNonSeekableWindowsKeepTheirOwnStartingPoint() {
        assertEquals(C.TIME_UNSET,OnDemandResume.selectPosition(1000,28_000_000,true,true))
        assertEquals(C.TIME_UNSET,OnDemandResume.selectPosition(1000,28_000_000,false,false))
    }
}
