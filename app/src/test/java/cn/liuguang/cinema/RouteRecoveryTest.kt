package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RouteRecoveryTest {
    private val site = Site("https://catalog.example/repo","test","源",4,"https://catalog.example/api")
    private val episodes = listOf(
        Line("原线路",listOf(Episode("第2集","id-2"))),
        Line("错集",listOf(Episode("第1集","wrong"))),
        Line("重复",listOf(Episode("第2集","dup"),Episode("02","dup-2"))),
        Line("备用",listOf(Episode("第1集","first"),Episode("第02集","backup"))),
        Line("另一条",listOf(Episode("第2集","second"))),
        Line("额外",listOf(Episode("第2集","last")))
    )
    private val item = Playback(Film(site.hash,"show","测试",lines=episodes),start=18200,
        headers=mapOf("Cookie" to "test"),subtitle="sub",danmaku="dm",streamHeaders=mapOf("address" to emptyMap()))

    @Test fun emptyAddressDiffersFromRejectedOrUnauthorizedContent() {
        fun parse(text:String) = EpisodeAddress.extract(site,item,site.api,text)
        assertTrue(parse("""{"url":"","parse":0}""").emptyAddress)
        assertTrue(parse("""{"url":[],"msg":"解析失败"}""").emptyAddress)
        assertTrue(parse("""{"data":{"url":null},"status":200}""").emptyAddress)
        assertTrue(parse("""{"url":"","code":0,"msg":"成功"}""").emptyAddress)
        for (raw in listOf("{}","""{"status":403,"url":""}""","""{"status":"error","data":{"url":[]}}""",
            """{"success":false,"url":""}""","""{"errorCode":401,"url":null}""","""{"result":{"code":"403"}}""",
            """{"login":true,"url":""}""","""{"permission":false,"url":""}""","""{"url":[],"code":403}""","""{"url":null,"msg":"会员专享"}""",
            """{"url":[],"error":"permission"}""","""{"parse":1,"url":""}""",
            """{"url":"https://site.example/login"}""","""{"url":"file:///secret"}""")) {
            assertFalse(raw,parse(raw).emptyAddress)
        }
    }

    @Test fun unsupportedDirectSlotsCanOnlyUseConfirmedPartsAndStopAtDenials() = runBlocking {
        val calls = mutableListOf<Int>()
        val result = resolveSameEpisode(item,site,true,{}) { value ->
            calls += value.line
            if (value === item) throw UnsupportedDirectAddress()
            value.copy(stream="https://cdn.example/file.mp4",resolvedIndex=value.index)
        }
        assertEquals(listOf(0,3),calls)
        assertEquals(item.start,result.start)
        calls.clear()
        try {
            resolveSameEpisode(item,site,true,{}) { value ->
                calls += value.line
                if (value === item) throw UnsupportedDirectAddress()
                throw UserProblem("403")
            }
            fail("permission failure")
        } catch (failure: UserProblem) { assertEquals("403",failure.message) }
        assertEquals(listOf(0,3),calls)
    }

    @Test fun onlyUniqueMatchingPartsRetainProgressAndResetOldTrackState() = runBlocking {
        val calls=mutableListOf<Int>()
        val result=resolveSameEpisode(item,site,true,{}) { value ->
            calls += value.line
            if (value===item) throw EmptyPlaybackAddress()
            assertEquals("backup",value.episode.url)
            value.copy(stream="https://cdn.example/movie.mp4",resolvedIndex=value.index)
        }
        assertEquals(listOf(0,3),calls)
        assertEquals(1,result.index)
        assertEquals(18200L,result.start)
        assertTrue(result.headers.isEmpty() && result.streamHeaders.isEmpty() && result.subtitle.isEmpty() && result.danmaku.isEmpty())
        val ambiguous=item.copy(line=2)
        assertFalse(ambiguous.sameEpisodeRoutes(site).any())
        assertFalse(item.copy(live=true).sameEpisodeRoutes(site).any())
        assertFalse(item.sameEpisodeRoutes(site.copy(fromPeer=true)).any())
        assertFalse(item.sameEpisodeRoutes(site.copy(changeable=false)).any())
        val cloud=site.copy(type=3,api="csp_WoggCAT",jar="https://catalog.example/c.jar")
        assertFalse(item.copy(film=item.film.copy(site=cloud.hash)).sameEpisodeRoutes(cloud).any())
    }

    @Test fun manualModeLimitAndPermissionFailureDoNotCascade() = runBlocking {
        for (automatic in listOf(false,true)) {
            val called=mutableListOf<Int>()
            try {
                resolveSameEpisode(item,site,automatic,{}) { called += it.line; throw EmptyPlaybackAddress() }
                fail("no addresses")
            } catch (_: EmptyPlaybackAddress) { }
            assertEquals(if (automatic) listOf(0,3,4,5) else listOf(0),called)
        }
        val extraLines = episodes + listOf(
            Line("线路6",listOf(Episode("第2集","six"))),
            Line("线路7",listOf(Episode("第2集","seven"))),
            Line("线路8",listOf(Episode("第2集","eight")))
        )
        val many = item.copy(film=item.film.copy(lines=extraLines))
        val capped = mutableListOf<Int>()
        try {
            resolveSameEpisode(many,site,true,{}) { capped += it.line; throw EmptyPlaybackAddress() }
            fail("capped")
        } catch (_: EmptyPlaybackAddress) { }
        assertEquals(5,capped.size) // MAX_AUTO_LINES (5)
        val denied=UserProblem("需要授权")
        var count=0
        try { resolveSameEpisode(item,site,true,{}) { count++; throw denied }; fail("should reject") }
        catch (fault: UserProblem) { assertSame(denied,fault) }
        assertEquals(1,count)
    }

    @Test fun officialChallengeAndPermissionFailuresNeverFallThroughToSniffingOrAnotherLine() = runBlocking {
        for (problem in listOf(BiliVerificationNeeded(), BiliPermissionProblem("登录已失效",expired=true),
                BiliPermissionProblem("内容权限"))) {
            var attempts = 0
            try {
                resolveSameEpisode(item,site,true,{}) {
                    attempts++
                    playbackAttempt<Unit> { throw problem }
                    throw EmptyPlaybackAddress()
                }
                fail("A failed protected call must not supply an address")
            } catch (actual: UserProblem) { assertSame(problem,actual) }
            assertEquals(1,attempts)
        }
        assertNull(playbackAttempt<Unit> { throw IllegalArgumentException("bad envelope") })
    }

    @Test fun aFailedResolvedLineNeverLoopsToAnEarlierEmptyLine() = runBlocking {
        val viaBackup = resolveSameEpisode(item,site,true,{}) { value ->
            if (value===item) throw EmptyPlaybackAddress()
            value.copy(stream="https://cdn.example/video.mp4",resolvedIndex=value.index)
        }
        assertEquals(setOf(0),viaBackup.unavailableLines)
        val next = requireNotNull(viaBackup.nextRecovery(site,emptySet(),31450))
        assertEquals(4,next.line)
        assertEquals(31450L,next.start)
        assertEquals(setOf(0,3),next.unavailableLines)
        val last = requireNotNull(next.nextRecovery(site,emptySet(),38000))
        assertEquals(5,last.line)
        assertEquals(setOf(0,3,4),last.unavailableLines)
        assertNull(last.nextRecovery(site,emptySet(),42000))
        assertTrue(last.selectEpisode(0,0).unavailableLines.isEmpty())
        assertNull(item.copy(line=2).nextRecovery(site,emptySet(),100))
        assertNull(item.nextRecovery(null,emptySet(),0))
        assertNull(item.nextRecovery(site.copy(changeable=false),emptySet(),0))
    }

    @Test fun liveRecoveryStaysOnTheChannelAndDropsPriorCredentials() {
        val channel = item.copy(live=true,film=item.film.copy(site="live",lines=listOf(
            Line("1",listOf(Episode("新闻","https://live.example/one"))),
            Line("2",listOf(Episode("新闻","https://live.example/one"))),
            Line("3",listOf(Episode("其他","https://live.example/two"))),
            Line("4",listOf(Episode("新闻","https://more.example/three"))))))
        val next = requireNotNull(channel.nextRecovery(null,emptySet(),999))
        assertEquals(3,next.line)
        assertTrue(next.headers.isEmpty())
        assertEquals(0L,next.start)
        assertNull(channel.nextRecovery(null,setOf(0,3),999))
    }

    @Test fun cancellationTimeoutAndOldSessionsCannotCommitResults() = runBlocking {
        val entered=CompletableDeferred<Unit>()
        var interrupted=false
        val task=async {
            resolveSameEpisode(item,site,true,{}) {
                if (it===item) throw EmptyPlaybackAddress()
                entered.complete(Unit)
                try { awaitCancellation() } finally { interrupted=true }
            }
        }
        withTimeout(2500) { entered.await() }
        task.cancelAndJoin()
        assertTrue(interrupted)
        var visits=0
        try {
            resolveSameEpisode(item,site,true,{},timeoutMs=80) {
                visits++
                if (it===item) throw EmptyPlaybackAddress()
                awaitCancellation()
            }
            fail("should time out")
        } catch (_: EmptyPlaybackAddress) { }
        assertEquals(2,visits)
        var current=true
        try {
            resolveSameEpisode(item,site,true,{ if (!current) throw UserProblem("已切仓") }) {
                if (it===item) throw EmptyPlaybackAddress()
                current=false
                it.copy(stream="https://cdn.example/old.mp4",resolvedIndex=it.index)
            }
            fail("committed stale media")
        } catch (e: UserProblem) { assertEquals("已切仓",e.message) }
    }
}
