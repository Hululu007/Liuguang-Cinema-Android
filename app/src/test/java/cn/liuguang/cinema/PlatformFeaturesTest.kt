package cn.liuguang.cinema

import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.CastStart
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.FocusPayload
import cn.liuguang.cinema.platform.SystemIntegration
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

    @Test fun islandProgressIsMeasuredOrExplicitlyUnknown() {
        val payload = FocusPayload("downloads", title = "测试", content = "", progress = Int.MAX_VALUE, progressMax = Int.MAX_VALUE)
        assertEquals(100, FocusIslandNotifier.percent(payload))
        assertEquals(-1, FocusIslandNotifier.percent(payload.copy(progressMax = 0)))
        assertEquals(-1, FocusIslandNotifier.percent(payload.copy(indeterminate = true)))
        assertEquals(-1, FocusIslandNotifier.percent(FocusIslandNotifier.downloadPayload("测试", 50, 0)))
        assertEquals(0, FocusIslandNotifier.percent(FocusIslandNotifier.downloadPayload("测试", -10, 100)))
        val paused = FocusIslandNotifier.downloadPayload("测试", 42, 100, paused = true)
        assertEquals("已暂停", paused.state)
        assertEquals("暂停 42%", FocusIslandNotifier.pillText(paused))
        assertEquals(FocusIslandNotifier.Tone.NEUTRAL, FocusIslandNotifier.tone(paused))
        val complete = FocusIslandNotifier.downloadPayload("测试", 120, 100)
        assertEquals("下载完成", FocusIslandNotifier.pillText(complete))
        assertEquals(FocusIslandNotifier.Tone.COMPLETE, FocusIslandNotifier.tone(complete))
        assertFalse(FocusIslandNotifier.downloadPayload("测试", 0, 0, paused = true).indeterminate)
    }

    @Test fun playbackAndCastingKeepPauseStateAndRealClock() {
        val film = singleFilm("测试影片", "https://example.org/test.mp4", "demo")
        val item = Playback(film)
        val playing = FocusIslandNotifier.playbackPayload(item, true, 42_000, 100_000)
        assertEquals("00:42 / 01:40", playing.content.substringAfterLast(" · "))
        assertEquals("播放 42%", FocusIslandNotifier.pillText(playing))
        assertEquals(FocusIslandNotifier.Tone.ACTION, FocusIslandNotifier.tone(playing))
        val cast = FocusIslandNotifier.playbackPayload(item.copy(cast = CastStart(paused = true, level = 100)), false, 42_000, 100_000)
        assertEquals("投屏已暂停", cast.state)
        assertEquals("投屏暂停 42%", FocusIslandNotifier.pillText(cast))
        assertEquals(FocusIslandNotifier.Tone.NEUTRAL, FocusIslandNotifier.tone(cast))
        val live = FocusIslandNotifier.playbackPayload(item.copy(live = true), true, 42_000, 100_000)
        assertEquals(-1, FocusIslandNotifier.percent(live))
        assertEquals("直播中", FocusIslandNotifier.pillText(live))
        assertFalse(live.content.contains("%"))
        assertEquals(-1, FocusIslandNotifier.percent(FocusIslandNotifier.playbackPayload(item, true, 100, 0)))
    }

    @Test fun linkStatesDoNotTurnFailuresOrWaitingIntoProgress() {
        for ((status, state) in listOf("正在通过局域网连接 测试电脑" to "正在连接",
            "等待 测试电脑 上线" to "等待连接", "需要允许访问局域网" to "需要授权",
            "配对未完成，请重新扫码" to "配对未完成", "尚未连接" to "未连接",
            "等待电脑上线 · 正在切换连接方式" to "切换线路")) {
            val payload = FocusIslandNotifier.linkPayload(false, status)
            assertEquals(state, payload.state)
            assertEquals(-1, FocusIslandNotifier.percent(payload))
            assertFalse(FocusIslandNotifier.pillText(payload).contains("%"))
            assertEquals(state in setOf("正在连接", "切换线路"), payload.indeterminate)
        }
        val connected = FocusIslandNotifier.linkPayload(true, "已连接 测试电脑 · 蓝牙")
        assertEquals("电脑已连接", FocusIslandNotifier.pillText(connected))
        assertEquals(FocusIslandNotifier.Tone.CONNECTION, FocusIslandNotifier.tone(connected))
    }

    @Test fun notificationDemoDoesNotClaimPlaybackOrSystemValidation() {
        for (pct in listOf(0, 18, 42, 68, 92, 100)) {
            val payload = FocusIslandNotifier.previewPayload(pct)
            assertTrue(payload.title.contains("演示"))
            assertTrue(payload.content.contains("模拟进度 $pct%"))
            assertFalse(payload.content.contains("更新正常"))
            assertFalse(payload.state.contains("播放"))
            assertEquals(pct, FocusIslandNotifier.percent(payload))
        }
        val auth = FocusIslandNotifier.authCompletePayload("测试客户端")
        assertEquals(-1, FocusIslandNotifier.percent(auth))
        assertEquals("授权完成", auth.smallText)
        assertTrue(auth.content.contains("返回流光影院"))
        assertTrue(auth.shareText.isEmpty() && auth.shareContent.isEmpty())
        assertEquals(FocusIslandNotifier.Tone.COMPLETE, FocusIslandNotifier.tone(auth))
    }

    @Test fun systemPermissionDetectionDoesNotProveIslandRendering() {
        val focus = SystemIntegration.focusCapabilityDetail(true, true)
        assertTrue(focus.contains("接口返回允许") && focus.contains("仍由系统"))
        assertTrue(SystemIntegration.focusCapabilityDetail(true, null).contains("不能据此判断"))
        assertTrue(SystemIntegration.focusCapabilityDetail(false, null).contains("不适用"))
        assertTrue(SystemIntegration.promotedCapabilityDetail(35, null).contains("标准通知"))
        assertTrue(SystemIntegration.promotedCapabilityDetail(36, null).contains("未能读取"))
        val promoted = SystemIntegration.promotedCapabilityDetail(36, true)
        assertTrue(promoted.contains("申请") && promoted.contains("由系统决定"))
        assertFalse(promoted.contains("超级岛已连通"))
    }
}
