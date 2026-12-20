package cn.liuguang.cinema

import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.platform.AuthorizationPhase
import cn.liuguang.cinema.platform.AuthorizationTimeline
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.ui.SpiderActionParser
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuthorizationTimelineTest {
    @Test fun activeTicketUsesElapsedTimeAndDoesNotRegressAfterScanning() {
        val time = AuthorizationTimeline(AuthorizationPhase.REPEAT,5_000L,82_000L)
        val initial = time.state(5_000L)
        assertEquals(90,initial.seconds)
        time.accept(AuthorizationPhase.WAITING,6_000L)
        assertEquals(initial,time.state(6_000L))
        time.accept(AuthorizationPhase.SCANNED,7_000L)
        time.accept(AuthorizationPhase.WAITING,8_000L)
        assertEquals(AuthorizationPhase.SCANNED,time.state(8_000L).phase)
        assertEquals(79_000L,time.remaining(8_000L))
        time.accept(AuthorizationPhase.RETRYING,9_000L)
        assertEquals(AuthorizationPhase.RETRYING,time.state(9_000L).phase)
        time.accept(AuthorizationPhase.WAITING,10_000L)
        assertEquals(AuthorizationPhase.SCANNED,time.state(10_000L).phase)
        assertEquals(AuthorizationPhase.DELAYED,time.state(22_000L).phase)
        time.accept(AuthorizationPhase.SCANNED,83_000L)
        assertEquals(5,time.state(83_000L).seconds)
        assertEquals(0,time.state(90_000L).seconds)
        assertNotEquals(AuthorizationPhase.SAVING,time.state(90_000L).phase)
    }

    @Test fun staleCallbacksCannotReopenAnAlreadyVerifiedTicket() {
        val time = AuthorizationTimeline(AuthorizationPhase.ALBUM,0,150_000L)
        time.accept(AuthorizationPhase.EXCHANGING,1000L)
        assertNull(time.remaining(1100L))
        time.accept(AuthorizationPhase.SCANNED,1100L)
        assertEquals(AuthorizationPhase.EXCHANGING,time.state(1100L).phase)
        time.accept(AuthorizationPhase.VERIFYING,1200L)
        time.accept(AuthorizationPhase.RETRYING,1300L)
        time.accept(AuthorizationPhase.SAVING,1400L)
        time.accept(AuthorizationPhase.VERIFYING,1500L)
        time.accept(AuthorizationPhase.WAITING,1000L)
        assertEquals(AuthorizationPhase.SAVING,time.state(30000L).phase)
        assertNull(time.state(30000L).seconds)
    }

    @Test fun siteDialogUsesOnlyFiniteStatusSignalsWithoutAnInventedCountdown() {
        val time = AuthorizationTimeline(AuthorizationPhase.SITE,0L)
        assertNull(time.state(95_000L).seconds)
        assertEquals(AuthorizationPhase.SITE,time.state(95_000L).phase)
        val data = SpiderActionParser.parse("""{"status":"scanned","msg":"token=private"}""")
        assertEquals(AuthorizationPhase.SCANNED,data.progress)
        assertNull(SpiderActionParser.parse("""{"msg":"已扫码"}""").progress)
        val payload = FocusIslandNotifier.sitePayload(LoginSite.UC,FocusIslandNotifier.SiteResult.NEXT_SCAN)
        assertEquals(NotificationChannels.AUTH,payload.channel)
        assertTrue(payload.title.contains("再次扫码"))
        assertNotEquals("auth_done",payload.id)
        assertFalse(payload.indeterminate)
        assertFalse(FocusIslandNotifier.buildParamJson(payload).contains("token=private"))
    }

    @Test fun everyPendingStepUpdatesNativeSummaryAndFitsTheIslandEnvelope() {
        for (phase in AuthorizationPhase.entries) {
            val payload = FocusIslandNotifier.authPendingPayload("UC 浏览器",AuthorizationTimeline.State(phase,25))
            assertEquals(NotificationChannels.AUTH_PENDING,payload.channel)
            assertTrue(payload.indeterminate)
            assertEquals(-1,FocusIslandNotifier.percent(payload))
            val text = FocusIslandNotifier.buildParamJson(payload,"cn.liuguang.cinema.sitelinkqa.debug")
            assertTrue(text.toByteArray().size <= 3072)
            val json = JSONObject(text).getJSONObject("param_v2")
            assertTrue(json.getBoolean("updatable"))
            assertFalse(json.getBoolean("filterWhenNoPermission"))
            assertEquals("reopen",json.getString("reopen"))
            assertEquals(payload.title,json.getJSONObject("baseInfo").getString("title"))
            assertTrue(json.getString("aodTitle").contains(phase.label))
            val island = json.getJSONObject("param_island")
            assertTrue(island.getJSONObject("smallIslandArea").getString("text").contains(phase.chip))
            assertEquals(phase.label,island.getJSONObject("bigIslandArea").getString("state"))
            assertEquals("",island.getJSONObject("shareData").getString("shareContent"))
        }
    }

    @Test fun promotionIsLimitedToActiveTasksAndStopsAtTheScanDeadline() {
        val island = FocusIslandNotifier
        val time = AuthorizationTimeline(AuthorizationPhase.ALBUM,1000L,30_000L)
        val pending = island.authPendingPayload("测试",time.state(1500L))
        val ended = island.authPendingPayload("测试",time.state(31_000L))
        assertTrue(island.requestPromotion(pending))
        assertFalse(island.requestPromotion(ended))
        assertFalse(ended.content.contains("扫一扫"))
        assertFalse(ended.indeterminate)
        assertEquals("等待授权结果",ended.state)
        assertEquals(NotificationChannels.AUTH_PENDING,ended.channel)
        assertTrue(island.requestPromotion(island.downloadPayload("样片",1,3)))
        assertTrue(island.requestPromotion(island.downloadPayload("样片",0,0)))
        assertTrue(island.requestPromotion(island.linkPayload(false,"正在连接电脑")))
        for (item in listOf(island.authCompletePayload("测试"),island.authFailurePayload("测试",true),
            island.downloadPayload("样片",2,3,paused=true),island.downloadPayload("样片",3,3),
            island.linkPayload(false,"等待连接"),island.linkPayload(true,"已连接电脑"),
            island.previewPayload(50),island.playbackPayload(null,true,1,100))) {
            assertFalse(island.requestPromotion(item))
        }
    }
}
