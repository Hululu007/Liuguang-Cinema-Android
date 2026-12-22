package cn.liuguang.cinema

import cn.liuguang.cinema.ui.moves
import cn.liuguang.cinema.ui.backTime
import cn.liuguang.cinema.ui.returnEase
import cn.liuguang.cinema.ui.MovieTaps
import cn.liuguang.cinema.ui.movingCorner
import cn.liuguang.cinema.ui.peerDirection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import cn.liuguang.cinema.ui.MenuOrigin
import cn.liuguang.cinema.ui.TransitionStyle
import cn.liuguang.cinema.ui.menuRevealAlpha
import cn.liuguang.cinema.ui.parentRecedeBlurDp
import cn.liuguang.cinema.ui.parentRecedeScale
import cn.liuguang.cinema.ui.parentRecedeShade
import cn.liuguang.cinema.ui.playerMotionDuration
import cn.liuguang.cinema.ui.playerTransitionAlpha
import cn.liuguang.cinema.ui.playerTransitionMs
import cn.liuguang.cinema.ui.playerTransitionScale
import cn.liuguang.cinema.ui.fastDisplayRate
import cn.liuguang.cinema.ui.FaceDownGate
import cn.liuguang.cinema.ui.ShellMotion
import cn.liuguang.cinema.ui.TiltFilter
import cn.liuguang.cinema.ui.shellMotion
import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class PhoneMotionTest {
    @Test fun voteForMeasured120HzWhenPlaylistLacksRateAndReleaseAtNormalSpeed() {
        val cadence = cn.liuguang.cinema.ui.VideoCadence()
        assertFalse(cadence.needsFastMode(-1f,1f,500,58))
        assertTrue(cadence.needsFastMode(-1f,1f,1000,118))
        assertTrue(cadence.needsFastMode(-1f,1f,1030,121))
        assertFalse(cadence.needsFastMode(-1f,1f,1500,148))
        assertFalse(cadence.needsFastMode(60f,1f,2000,178))
        assertTrue(cadence.needsFastMode(60f,2f,2100,181))
        assertFalse(cadence.needsFastMode(120f,.5f,2200,195))
    }
    @Test fun interruptedSlidesStayMonotoneAndFinishAtRest() {
        for (tv in listOf(false,true)) for (dist in listOf(.01f,.28f,1f)) for (v in listOf(-12f,0f,.12f,3.5f,11f)) {
            val clock = cn.liuguang.cinema.ui.StripTravel(dist,v,tv)
            assertEquals(0f,clock.position(0f),.0001f)
            assertEquals(1f,clock.position(1f),.0001f)
            assertEquals(0f,clock.velocity(1f),.0001f)
            var t=clock.advance(0f,6f,1f)
            val first=clock.position(t)
            t=clock.advance(t,8f,1f)
            assertTrue(clock.position(t)>first)
            repeat(50) {
                val next=clock.advance(t,if (it==4) 70f else 8.3333f,1f)
                assertTrue(clock.position(next) >= clock.position(t))
                t=next
            }
            assertEquals(1f,t,.0001f)
            assertEquals(1f,clock.advance(0f,1f,0f),.0001f)
            assertEquals(1f,clock.advance(.21f,240f,1f),.0001f)
            assertTrue(clock.advance(0f,8f,2f)<clock.advance(0f,8f,1f))
        }
    }
    @Test fun peerPagesHaveOneEntryRegardlessOfTabOrder() {
        for (from in Screen.primary) for (to in Screen.primary) {
            val expected = if (from == to) ShellMotion.None else ShellMotion.Peer
            assertEquals(expected,shellMotion(from,1,to,1,false))
        }
        assertEquals(ShellMotion.Peer,shellMotion(Screen.Settings,2,Screen.Cloud,2,false))
        assertEquals(0,ShellMotion.Peer.direction)
    }
    @Test fun drillDownAndReturnHaveOppositeDirectionsIncludingSearch() {
        for ((from,to,depth) in listOf(Triple(Screen.Home,Screen.Search,1),Triple(Screen.Search,Screen.Detail,2),
            Triple(Screen.Mine,Screen.Settings,1),Triple(Screen.Settings,Screen.SystemAdapt,2))) {
            val forward = shellMotion(from,depth,to,depth+1,false)
            val backward = shellMotion(to,depth+1,from,depth,false)
            assertEquals(ShellMotion.Forward,forward)
            assertEquals(ShellMotion.Backward,backward)
            assertEquals(1,forward.direction)
            assertEquals(-1,backward.direction)
        }
        assertEquals(ShellMotion.Backward,shellMotion(Screen.SystemAdapt,3,Screen.Home,1,false))
    }
    @Test fun reducedMotionAndSamePageChangesNeverStartPageMotion() {
        for (from in Screen.entries) for (to in Screen.entries) {
            assertEquals(ShellMotion.None,shellMotion(from,1,to,2,true))
            assertEquals(ShellMotion.None,shellMotion(from,3,to,1,true))
        }
        for (page in Screen.entries) {
            assertEquals(ShellMotion.None,shellMotion(page,1,page,1,false))
            assertEquals(ShellMotion.None,shellMotion(page,2,page,3,false))
        }
    }
    @Test fun playerBoundaryDoesNotAddAnotherPageAnimation() {
        for (page in Screen.entries) {
            assertEquals(ShellMotion.None,shellMotion(page,2,Screen.Player,3,false))
            assertEquals(ShellMotion.None,shellMotion(Screen.Player,3,page,2,false))
        }
    }
    @Test fun exactlyOneLayerMovesAndReturnOnlyMovesTheOutgoingPage() {
        for (motion in ShellMotion.entries) {
            assertEquals(motion in setOf(ShellMotion.Peer,ShellMotion.Forward),motion.moves(incoming = true))
            assertEquals(motion == ShellMotion.Backward,motion.moves(incoming = false))
            assertFalse(motion.moves(incoming = true) && motion.moves(incoming = false))
        }
        assertEquals(1,peerDirection(Screen.Home,Screen.Mine))
        assertEquals(-1,peerDirection(Screen.Mine,Screen.Home))
        assertEquals(0f,movingCorner(1f),.001f)
        for (step in 0..90) assertTrue(movingCorner(step/100f) > 5f)
        assertTrue(movingCorner(.5f) >= 30f)
    }
    @Test fun tiledRevealsExpandWholeBoundsWithoutDistortion() {
        val origins = listOf(
            MenuOrigin(Screen.Mine,Screen.Settings,Rect(.125f,.75f,.875f,.875f),14f,TransitionStyle.Menu),
            MenuOrigin(Screen.Home,Screen.Detail,Rect(.06f,.22f,.44f,.58f),22f,TransitionStyle.Card),
            MenuOrigin(Screen.Home,Screen.Detail,Rect(.08f,.35f,.92f,.56f),22f,TransitionStyle.Card),
            MenuOrigin(Screen.Home,Screen.Search,Rect(.10f,.06f,.82f,.11f),24f,TransitionStyle.Pill)
        )
        for (origin in origins) for (size in listOf(Size(1080f,2400f),Size(2400f,1080f))) {
            val start = origin.frame(size,0f)
            assertEquals(size.width*origin.bounds.left,start.left,.01f)
            assertEquals(size.height*origin.bounds.top,start.top,.01f)
            assertEquals(size.width*origin.bounds.right,start.right,.01f)
            assertEquals(size.height*origin.bounds.bottom,start.bottom,.01f)
            val source = origin.sourceSize(size)
            assertEquals(start.width,source.width,.01f)
            assertEquals(start.height,source.height,.01f)
            assertEquals((origin.bounds.width*size.width)/(origin.bounds.height*size.height),source.width/source.height,.0001f)
            var previous = start
            var previousScale = origin.contentScale(0f)
            assertEquals(maxOf(origin.bounds.width,origin.bounds.height).coerceIn(.20f,1f),previousScale,.0001f)
            for (step in 1..120) {
                val p = step/120f
                val frame = origin.frame(size,p)
                assertTrue(frame.left <= previous.left+.001f && frame.top <= previous.top+.001f &&
                    frame.right >= previous.right-.001f && frame.bottom >= previous.bottom-.001f)
                val scale = origin.contentScale(p)
                assertTrue(scale + .0001f >= previousScale)
                assertTrue(scale in 0f..1f)
                assertEquals(scale,origin.revealScale(p),0f)
                previous = frame
                previousScale = scale
            }
            assertEquals(Rect(0f,0f,size.width,size.height),previous)
            assertEquals(1f,previousScale,.0001f)
            assertEquals(origin.cornerDp,origin.cornerAt(0f),.001f)
            assertEquals(0f,origin.cornerAt(1f),.001f)
        }
    }
    @Test fun closedMenuLeavesNoContentsToFlashOnRemoval() {
        val origin = MenuOrigin(Screen.Mine,Screen.Settings,Rect(.02f,.638f,.98f,.71f),14f)
        val size = Size(1220f,2712f)
        assertEquals(0f,menuRevealAlpha(0f),0f)
        assertEquals(1f,menuRevealAlpha(.14f),.0001f)
        assertEquals(1f,menuRevealAlpha(1f),0f)
        var previous = 0f
        var previousAlpha = 0f
        repeat(501) { step ->
            val t = step / 500f
            val frame = origin.frame(size,t)
            assertTrue(frame.height + .001f >= previous)
            previous = frame.height
            val alpha = menuRevealAlpha(t)
            assertTrue(alpha + .0001f >= previousAlpha)
            assertTrue(alpha in 0f..1f)
            previousAlpha = alpha
        }
        assertEquals(1f,previousAlpha,.0001f)
    }
    @Test fun predictiveProgressFollowsFingerInBothDirections() {
        for (step in (0..240) + (240 downTo 0)) {
            val distance = step / 240f
            assertEquals(distance,returnEase.transform(backTime(distance)),.0005f)
        }
        assertEquals(0f,backTime(0f),0f)
        assertEquals(1f,backTime(1f),0f)
    }
    @Test fun playerTransitionIsSmoothAndCutsUnderReducedMotion() {
        assertEquals(210,playerTransitionMs)
        assertEquals(0,playerMotionDuration(true))
        assertEquals(210,playerMotionDuration(false))
        assertEquals(0f,playerTransitionAlpha(0f),0f)
        assertEquals(1f,playerTransitionAlpha(1f),0f)
        assertEquals(.985f,playerTransitionScale(0f),.0001f)
        assertEquals(1f,playerTransitionScale(1f),.0001f)
        var alpha = 0f
        var scale = 0f
        for (step in 0..120) {
            val p = step / 120f
            val a = playerTransitionAlpha(p)
            val s = playerTransitionScale(p)
            assertTrue(a >= alpha-.0001f && s >= scale-.0001f)
            assertTrue(a in 0f..1f)
            assertTrue(s in .985f..1f)
            alpha = a
            scale = s
        }
        assertEquals(1f,parentRecedeScale(0f),.0001f)
        assertEquals(.978f,parentRecedeScale(1f),.0002f)
        assertEquals(.958f,parentRecedeScale(1f,TransitionStyle.Card),.0002f)
        assertEquals(0f,parentRecedeShade(0f),.0001f)
        assertTrue(parentRecedeShade(1f) > 0f && parentRecedeShade(1f) < .25f)
        assertEquals(0f,parentRecedeBlurDp(0f,TransitionStyle.Card),.0001f)
        assertTrue(parentRecedeBlurDp(1f,TransitionStyle.Card) > parentRecedeBlurDp(1f,TransitionStyle.Menu))
        assertEquals(0f,parentRecedeBlurDp(1f,null),.0001f)
    }
    @Test fun movieTapSequencePromotesOnlyANearbySecondRelease() {
        val taps = MovieTaps(35,300,64f)
        assertFalse(taps.double(0,Offset.Zero))
        assertTrue(taps.double(125,Offset(20f,20f)))
        assertFalse(taps.double(190,Offset.Zero))
        assertFalse(taps.double(350,Offset(121f,0f)))
        taps.reset()
        assertFalse(taps.double(450,Offset(124f,0f)))
        assertFalse(taps.double(810,Offset(124f,0f)))
        assertFalse(taps.double(830,Offset(124f,0f)))
    }
    @Test fun menuRevealMatchesBothEndsAndGrowsMonotonicallyAcrossRotation() {
        val origin = MenuOrigin(Screen.Mine,Screen.Settings, Rect(.125f,.75f,.875f,.875f))
        for (size in listOf(Size(1080f,2400f),Size(2400f,1080f))) {
            var before = origin.frame(size,0f)
            assertEquals(size.width*.125f,before.left,0.01f)
            assertEquals(size.height*.75f,before.top,0.01f)
            repeat(120) { n ->
                val frame = origin.frame(size,(n+1)/120f)
                assertTrue(frame.left <= before.left && frame.top <= before.top &&
                    frame.right >= before.right && frame.bottom >= before.bottom)
                before = frame
            }
            assertEquals(Rect(0f,0f,size.width,size.height),before)
        }
    }
    @Test fun displayVoteOnlyUsesSupportedFastRatesAndRespectsExistingPreferences() {
        val rates = listOf(59.94f,60f,90f,120f,Float.NaN,Float.POSITIVE_INFINITY)
        assertEquals(120f,fastDisplayRate(rates,false,0f,0))
        assertNull(fastDisplayRate(rates,true,0f,0))
        assertNull(fastDisplayRate(rates,false,24f,0))
        assertNull(fastDisplayRate(rates,false,0f,3))
        assertNull(fastDisplayRate(listOf(60f),false,0f,0))
    }
    @Test fun gravityRebasesAndRejectsImpulses() {
        val filter = TiltFilter()
        assertNull(filter.update(0f,0f,0f,0,1L))
        assertEquals(Offset.Zero,filter.update(0f,9.8f,0f,0,50_000_000L))
        val first = checkNotNull(filter.update(3f,9.2f,0f,0,110_000_000L))
        assertTrue(first.x in 0.02f..0.6f)
        assertNull(filter.update(0f,9.8f,0f,0,90_000_000L))
        assertNull(filter.update(0f,9.8f,15f,0,120_000_000L))
        assertEquals(Offset.Zero,filter.update(9.8f,0f,0f,1,130_000_000L))
        assertEquals(Offset.Zero,filter.update(9.8f,0f,0f,1,1_800_000_000L))
    }
    @Test fun pauseRequiresFaceUpThenStableInversion() {
        val gate = FaceDownGate()
        fun sample(ms:Long,z:Float = -9.81f) = gate.update(0f,0f,z,ms)
        for (i in 0L..1400L step 100) assertFalse(sample(i))
        assertFalse(sample(1500,9.8f))
        for (i in 1600L..2100L step 100) assertFalse(sample(i))
        assertFalse(sample(2200,0.5f))
        for (i in 2300L..3100L step 100) assertFalse(sample(i))
        assertTrue(sample(3200))
        for (i in 3300L..5200L step 100) assertFalse(sample(i))
        assertFalse(sample(5300,9.8f))
        assertFalse(sample(5400))
        assertFalse(sample(6700))
    }
    @Test fun liveTuneDoesNotCarryHeadersOrOffsets() {
        val a = Channel("A","新闻",listOf("https://example.org/1","https://example.org/2"))
        val b = Channel("B","新闻",listOf("https://example.org/3"),tvgId = "two")
        val queue = Broadcast(listOf(a,b),"fixture",mapOf("two" to listOf(Programme("two","天气",500,1000))))
        val old = LiveCodec.playback(a,1,queue).copy(headers = mapOf("Test" to "a"),start = 20000)
        val fresh = checkNotNull(LiveCodec.tune(old,1))
        assertEquals("天气",queue.at(1,999)?.title)
        assertNull(queue.at(1,1000))
        assertNotEquals(a.key,b.key)
        assertEquals(b.urls.first(),fresh.episode.url)
        assertEquals(0L,fresh.start)
        assertTrue(fresh.live && fresh.headers.isEmpty())
        assertSame(queue,fresh.broadcast)
        assertNull(LiveCodec.tune(old,2))
    }
    @Test fun sameTitleRemakesRequireConfirmation() {
        val film = Film("x","1","再见",year = "2008")
        assertFalse(film.sameWorkAs(film.copy(site = "y",year = "2026")))
        assertTrue(film.sameWorkAs(film.copy(site = "z",name = " 再见 ")))
        assertFalse(film.sameWorkAs(film.copy(name = "再见 第二季")))
    }
}
