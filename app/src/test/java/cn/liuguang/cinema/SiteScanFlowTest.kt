package cn.liuguang.cinema

import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.platform.FocusIslandNotifier.SiteResult
import cn.liuguang.cinema.ui.*
import org.junit.Assert.*
import org.junit.Test

class SiteScanFlowTest {
    private val first = SpiderActionParser.parse(
        """{"title":"UC 扫码","type":"qr","qrcode":"ticket-1","step":1,
            "poll":{"action":"read-1","interval":3600},"refresh":"check-1"}""")

    private fun follow(input: String, previous: SpiderActionModel = first) =
        SpiderActionParser.parse(input,previous.title,previous).afterPoll(previous)

    @Test fun reopeningTheSameCommandCannotReuseAnOldSheetOrLogItsCode() {
        val site = Site("local","controlled","测试",1,"https://example.org/catalog")
        fun open() = SpiderActionRequest(site,"测试","ticket-1")
        val submitted = SpiderActionRequest(site,"测试","ticket-1",scriptDigest="test-grant",scriptRevision=5)
        assertNull(open().scriptDigest)
        assertNull(open().scriptRevision)
        assertFalse(submitted.toString().contains("test-grant"))
        assertNotEquals(open(),open())
        assertFalse(open().toString().contains("ticket-1"))
        assertFalse(first.toString().contains("ticket-1"))
    }

    @Test fun sameAlbumTicketSurvivesExplicitRepeatButSingleUseLinksAndExpiryRenew() {
        assertFalse(renewChallenge(50_000,true,true,true))
        assertFalse(renewChallenge(500,true,true,true))
        assertTrue(renewChallenge(0,true,true,true))
        assertTrue(renewChallenge(50_000,false,false,true))
        assertTrue(renewChallenge(110_000,true,false,false))
        assertTrue(renewChallenge(110_000,true,false,true))
        assertTrue(renewChallenge(110_000,true,true,false))
        assertFalse(renewChallenge(110_000,false,false,true))
        assertTrue(LoginSite.UC.destinationLinks("https://su.uc.cn/1_n0ZCv?client_id=381&token=dry").isEmpty())
        assertTrue(LoginSite.BAIDU.destinationLinks("https://wappass.baidu.com/wp/?sign=dry").isEmpty())
    }

    @Test fun interimPollKeepsDisplayedCodeAndNeverSubmitsLogin() {
        for (raw in listOf("已扫码，等待确认", """{"status":"scanned","type":"qr","msg":"等待授权"}""",
            """{"type":"qrcode","qrcode":"ticket-1"}""")) {
            val pending = follow(raw)
            assertFalse(pending.terminal)
            assertEquals("ticket-1",pending.qrContent)
            assertEquals(first.scanStep,pending.scanStep)
            assertEquals("read-1",pending.pollAction)
            assertEquals(3600L,pending.pollIntervalMs)
            assertEquals("check-1",pending.refreshAction)
            assertEquals(LoginSite.UC,pending.suggestedLogin)
        }
        assertEquals("",follow("""{"msg":"请稍后手动刷新","poll":false}""").pollAction)
        assertEquals("read-latest",follow("""{"msg":"等待授权","poll":"read-latest"}""").pollAction)
    }

    @Test fun explicitSecondStepKeepsOnlyItsOwnCodeAndStatusOperation() {
        for (field in listOf("next","nextStep","data")) {
            val second = follow("""{"status":"success","$field":{"type":"qr","qrcode":"ticket-2",
                "title":"百度网盘确认","poll":{"action":"read-2","interval":500}}}""")
            assertTrue(second.replacesQr(first))
            assertFalse(second.terminal)
            assertEquals("ticket-2",second.qrContent)
            assertEquals(LoginSite.BAIDU,second.suggestedLogin)
            assertEquals("read-2",second.pollAction)
            assertEquals(1500L,second.pollIntervalMs)
            assertEquals("",second.refreshAction)
            val done = follow("""{"status":"success","qrcode":"ticket-2","poll":"read-2"}""",second)
            assertTrue(done.terminal)
            assertEquals(SiteResult.SUCCESS,done.result)
            assertFalse(done.hasQr)
            assertEquals("",done.pollAction)
        }
        val noPoll = follow("""{"status":"success","next":{"qr":"ticket-3","actionId":"login"}}""")
        assertTrue(noPoll.hasQr)
        assertFalse(noPoll.terminal)
        assertEquals("",noPoll.pollAction)
        assertEquals("",noPoll.refreshAction)
    }

    @Test fun fixedImageUrlCanRepresentAnotherPhaseWithoutReplayingThePriorCommand() {
        val before = follow("""{"qrUrl":"https://example.org/qr.png","step":1,"poll":"old"}""")
        val after = follow("""{"qrUrl":"https://example.org/qr.png","step":2,"status":"success"}""",before)
        assertTrue(after.replacesQr(before))
        assertEquals(before.imageUrl,after.imageUrl)
        assertFalse(after.terminal)
        assertEquals("",after.pollAction)
        assertTrue(follow("""{"status":"completed"}""",after).terminal)
    }

    @Test fun refusalExpiryAndCancellationDiscardAllStaleCodes() {
        for ((raw,state) in listOf(
            """{"status":"denied","next":{"qr":"no"}}""" to SiteResult.FAILED,
            """{"status":"success","code":403,"data":{"qr":"no"}}""" to SiteResult.FAILED,
            """{"status":"success","success":false,"nextStep":{"qr":"no"}}""" to SiteResult.FAILED,
            """{"status":"canceled","qr":"no","poll":"forbidden"}""" to SiteResult.FAILED,
            """{"status":"expired","qr":"no","poll":"forbidden"}""" to SiteResult.EXPIRED,
            """{"status":"timeout","next":{"qr":"no"}}""" to SiteResult.EXPIRED
        )) {
            val result = follow(raw)
            assertEquals(state,result.result)
            assertTrue(result.terminal)
            assertFalse(result.hasQr)
            assertEquals("",result.pollAction)
        }
    }

    @Test fun budgetCoversRepeatedQueriesAndUnendingQrReplacement() {
        val budget = SitePollBudget()
        repeat(40) { assertTrue(budget.take(it*1500L)) }
        assertFalse(budget.take(61_000L))
        budget.newChallenge()
        assertTrue(budget.take(63_000L))
        assertFalse(budget.take(183_000L))
        repeat(7) { budget.newChallenge() }
        assertFalse(budget.available(184_000L))
        budget.reset()
        assertTrue(budget.take(185_000L))
    }
}
