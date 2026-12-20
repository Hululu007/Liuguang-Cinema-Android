package cn.liuguang.cinema

import cn.liuguang.cinema.ui.FeedRange
import cn.liuguang.cinema.ui.FeedCursor
import org.junit.Assert.*
import org.junit.Test

class FeedNavigationTest {
    @Test fun emptyPagesMayAdvanceButCursorsCannotLoopOrCrossDirectories() {
        val first = FeedCursor()
        assertEquals("a",first.advance("","a"))
        assertEquals("b",first.advance("a","b"))
        assertEquals("",first.advance("b","a"))
        assertEquals("a",FeedCursor().advance("b","a"))
        assertEquals("a",first.advance("","a"))
        assertEquals("",first.advance("a","a"))
        assertEquals("",first.advance("a"," "))
    }

    @Test fun restoredOffsetAndRemeasureAreNotPagingRequests() {
        val restored = FeedRange(30,29,7,backward=true,forward=false)
        assertFalse(restored.ready(gesture=false,fill=true,minimumItems=30))
        assertTrue(restored.ready(gesture=true,fill=false,minimumItems=30))
        assertFalse(restored.ready(gesture=true,fill=false,minimumItems=44))
        assertFalse(restored.copy(last=12,forward=true).ready(true,false,30))
        assertTrue(restored.copy(last=27,forward=true).ready(true,false,30))
    }

    @Test fun onlyOrdinaryCatalogMayFillAShortPageWithoutAnExplicitSwipe() {
        val short = FeedRange(2,1,2,backward=false,forward=false)
        assertTrue(short.ready(false,true,2))
        assertFalse(short.ready(false,false,2))
        assertTrue(short.ready(true,false,2))
        assertFalse(short.copy(last=-1,visible=0).ready(true,true,0))
        assertFalse(short.copy(last=0,forward=true).ready(true,true,2))
    }

    @Test fun aClippedOnlyRowCanContinueOnDownButDoesNotAutoFill() {
        val clipped = FeedRange(1,0,1,backward=false,forward=true)
        assertFalse(clipped.ready(gesture=false,fill=true,minimumItems=1))
        assertTrue(clipped.ready(gesture=true,fill=false,minimumItems=1))
        assertFalse(clipped.ready(gesture=true,fill=false,minimumItems=2))
    }
}
