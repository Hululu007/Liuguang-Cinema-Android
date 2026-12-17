package cn.liuguang.cinema

import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.platform.CinemaShare
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.FocusPayload
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.widget.WidgetSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Step5PlatformWidgetTest {
    private fun source(vararg paths: String): String =
        paths.map(::File).firstOrNull(File::exists)?.readText(Charsets.UTF_8)
            ?: error("Missing fixture: " + paths.joinToString())

    @Test fun focusIslandJsonHasRequiredProtocolAndStaysUnderLimit() {
        val payload = FocusPayload(
            id = "playback",
            title = "很长很长的测试影片标题\nCookie: SESSDATA=secret; token=abc",
            content = "第 12 集 · 正在播放 https://10.0.0.2/private?token=abc /storage/emulated/0/video.mp4",
            state = "正在播放",
            progress = 150,
            progressMax = 200,
            smallText = "播放中",
            shareTitle = "分享标题 Authorization: Bearer secret",
            shareContent = "file:///data/user/0/cn.liuguang.cinema/cache/private.mp4",
            shareText = "《测试》来自流光影院 token=secret"
        )
        val json = FocusIslandNotifier.buildParamJson(payload)
        assertTrue("island JSON must stay <= 3072 UTF-8 bytes",
            json.toByteArray(Charsets.UTF_8).size <= FocusIslandNotifier.MAX_JSON_BYTES)
        val root = JSONObject(json)
        val v2 = root.getJSONObject("param_v2")
        assertTrue(v2.has("baseInfo"))
        assertTrue(v2.has("progressInfo"))
        val island = v2.getJSONObject("param_island")
        assertTrue(island.has("bigIslandArea"))
        assertTrue(island.has("smallIslandArea"))
        assertTrue(island.has("shareData"))
        assertEquals(75, v2.getJSONObject("progressInfo").getInt("progress"))
        assertTrue(root.has("baseInfo") && root.has("progressInfo") && root.has("param_island"))
        assertFalse(json.contains("SESSDATA"))
        assertFalse(json.contains("Bearer"))
        assertFalse(json.contains("/storage/"))
        assertFalse(json.contains("/data/user/"))
        assertFalse(json.contains("token=abc"))
        assertEquals(100, FocusIslandNotifier.percent(payload.copy(progress = 500, progressMax = 100)))
        assertEquals(-1, FocusIslandNotifier.percent(payload.copy(progress = -1)))
        val huge = payload.copy(
            title = "超长标题".repeat(2000),
            content = "超长内容".repeat(3000),
            shareText = "分享".repeat(3000)
        )
        val limited = FocusIslandNotifier.buildParamJson(huge)
        assertTrue(limited.toByteArray(Charsets.UTF_8).size <= 3072)
        assertNotNull(JSONObject(limited).getJSONObject("param_v2"))
        assertEquals("播放中", FocusIslandNotifier.pillText(payload))
        assertEquals("下载 75%", FocusIslandNotifier.pillText(FocusIslandNotifier.downloadPayload("测试", 75, 100)))
        val castFilm = cn.liuguang.cinema.data.singleFilm("投屏影片", "http://192.168.1.2/v.mp4", "cast")
        val castPayload = FocusIslandNotifier.playbackPayload(
            cn.liuguang.cinema.data.Playback(castFilm, cast = cn.liuguang.cinema.data.CastStart(paused = false, level = 100)),
            playing = true, position = 42_000L, duration = 100_000L
        )
        assertEquals("投屏 42%", FocusIslandNotifier.pillText(castPayload))
        assertEquals("正在接收投屏", castPayload.state)
        assertEquals(listOf("media_playback", "site_link", "downloads", "updates", "live_island_v2"), NotificationChannels.all)
    }

    @Test fun shareSanitizesCredentialsLocalPathsAndClassifiesInbound() {
        val raw = "《片名》 Cookie: SESSDATA=abc; token=xyz Authorization: Bearer qwerty " +
            "file:///storage/emulated/0/a.mp4 /data/user/0/app/cache/x https://example.org/private?token=abc"
        val clean = CinemaShare.sanitizeText(raw)
        assertTrue(clean.contains("片名"))
        assertFalse(clean.contains("SESSDATA"))
        assertFalse(clean.contains("Bearer"))
        assertFalse(clean.contains("/storage/"))
        assertFalse(clean.contains("/data/user/"))
        assertFalse(clean.contains("token=abc"))
        assertNull(CinemaShare.safePublicLink("https://example.org/a?token=abc"))
        assertNull(CinemaShare.safePublicLink("https://user:pass@example.org/a"))
        assertNull(CinemaShare.safePublicLink("http://127.0.0.1/a"))
        assertEquals("https://example.org/movie/1",
            CinemaShare.safePublicLink("https://example.org/movie/1?utm=ok#frag"))

        val film = Film("demo", "1", "测试影片", year = "2024",
            webPage = "https://example.org/movie/1?token=secret")
        val filmShare = CinemaShare.filmText(film)
        assertTrue(filmShare.contains("测试影片"))
        assertFalse(filmShare.contains("secret"))
        assertFalse(filmShare.contains("http://"))

        assertEquals(CinemaShare.Kind.REPOSITORY,
            CinemaShare.inbound("看这个仓库 https://example.org/config.json")?.kind)
        assertEquals("https://example.org/config.json",
            CinemaShare.inbound("看这个仓库 https://example.org/config.json")?.target)
        assertEquals(CinemaShare.Kind.MEDIA,
            CinemaShare.inbound("https://media.example.org/index.m3u8")?.kind)
        assertEquals(CinemaShare.Kind.MAGNET,
            CinemaShare.inbound("magnet:?xt=urn:btih:abcdef&dn=demo")?.kind)
        assertEquals(CinemaShare.Kind.CLOUD,
            CinemaShare.inbound("https://pan.quark.cn/s/abc123")?.kind)
        val search = CinemaShare.inbound("  流浪地球 2  ")
        assertEquals(CinemaShare.Kind.SEARCH, search?.kind)
        assertEquals("流浪地球 2", search?.target)
        assertNull(CinemaShare.inbound("ftp://example.org/a"))
        val share = CinemaShare.notificationShareText("片名", "第 1 集")
        assertTrue(share.contains("片名") && share.contains("第 1 集"))
        assertFalse(share.contains("http"))
    }

    @Test fun widgetSnapshotsComputeProgressAndLinkState() {
        val history = JSONArray()
            .put(JSONObject().put("identity", "id1").put("vod_name", "测试影片").put("site", "demo"))
        val progress = JSONObject().put("id1", JSONObject()
            .put("line", "主线").put("episode", "第 2 集").put("position", 60_000L).put("duration", 120_000L))
        val normal = WidgetSnapshot.continueState(history, progress)
        assertTrue(normal.hasHistory)
        assertFalse(normal.playing)
        assertEquals("测试影片", normal.title)
        assertEquals("第 2 集", normal.episode)
        assertEquals(50, normal.percent)
        assertTrue("expected 01:00 in '${normal.statusText}'", normal.statusText.contains("01:00") && normal.statusText.contains("50%"))

        val playing = WidgetSnapshot.continueState(history, progress,
            liveTitle = "测试影片", liveEpisode = "第 3 集", livePosition = 30_000L,
            liveDuration = 120_000L, playing = true)
        assertTrue(playing.playing)
        assertEquals("第 3 集", playing.episode)
        assertEquals(25, playing.percent)
        assertTrue(playing.statusText.contains("正在播放"))

        assertFalse(WidgetSnapshot.continueState(JSONArray(), progress).hasHistory)
        assertFalse(WidgetSnapshot.continueState(history, progress, privateMode = true).hasHistory)
        assertEquals(0, WidgetSnapshot.progressPercent(10, 0))
        assertEquals(100, WidgetSnapshot.progressPercent(500, 120))
        assertEquals(0, WidgetSnapshot.progressPercent(-10, 120))
        assertEquals("02:00", WidgetSnapshot.formatClock(120))
        assertEquals("1:02:03", WidgetSnapshot.formatClock(3723))

        val connected = WidgetSnapshot.hubState(true, "已连接 电脑 · 蓝牙 · 3 个站点")
        assertTrue(connected.connected)
        assertEquals("已连接", connected.shortStatus)
        val waiting = WidgetSnapshot.hubState(true, "等待扫码 · 剩余 100 秒")
        assertFalse(waiting.connected)
        assertEquals("等待扫码", waiting.shortStatus)
        val off = WidgetSnapshot.hubState(false, "已连接")
        assertFalse(off.connected)
        assertTrue(off.status.contains("已关闭"))
    }

    @Test fun systemProfileAndManifestDeclareDualWidgets() {
        val hyper = SystemIntegration.profileFrom("OS3.0.2.0", "20260300", "", "Xiaomi", "Xiaomi",
            "23127PN0CC", "16", 36)
        assertTrue(hyper.hyperOs)
        assertFalse(hyper.miui)
        assertTrue(hyper.osLabel.contains("澎湃OS"))
        val miui = SystemIntegration.profileFrom("", "", "V14.0.1", "Xiaomi", "Redmi",
            "M2102", "13", 33)
        assertTrue(miui.miui)
        assertFalse(miui.hyperOs)
        assertTrue(miui.osLabel.contains("MIUI"))
        val native = SystemIntegration.profileFrom("", "", "", "Google", "Google",
            "Pixel 8", "15", 35)
        assertFalse(native.hyperOs)
        assertFalse(native.miui)
        assertTrue(native.osLabel.contains("Android"))

        val manifest = source("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml",
            "../app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("POST_PROMOTED_NOTIFICATIONS"))
        assertTrue(manifest.contains("READ_MEDIA_VIDEO"))
        assertTrue(manifest.contains("READ_MEDIA_AUDIO"))
        assertTrue(manifest.contains("READ_MEDIA_IMAGES"))
        assertTrue(manifest.contains("READ_MEDIA_VISUAL_USER_SELECTED"))
        assertTrue(manifest.contains("enableOnBackInvokedCallback=\"true\""))
        assertTrue(manifest.contains(".widget.ContinueWatchingWidgetProvider"))
        assertTrue(manifest.contains(".widget.CinemaHubWidgetProvider"))
        assertTrue(manifest.contains("ContinueWatchingWidgetProvider\" android:exported=\"true\""))
        assertTrue(manifest.contains("CinemaHubWidgetProvider\" android:exported=\"true\""))
        assertTrue(manifest.contains("android.appwidget.action.APPWIDGET_UPDATE"))
        assertTrue(manifest.contains("android.appwidget.provider"))
        assertFalse("miuiWidget=true hides unregistered apps from HyperOS Android Widgets picker", manifest.contains("\"miuiWidget\""))
        assertFalse(manifest.contains(".widgets.WidgetEngine"))
        val continueInfo = source("src/main/res/xml/widget_continue_info.xml",
            "app/src/main/res/xml/widget_continue_info.xml", "../app/src/main/res/xml/widget_continue_info.xml")
        val hubInfo = source("src/main/res/xml/widget_hub_info.xml",
            "app/src/main/res/xml/widget_hub_info.xml", "../app/src/main/res/xml/widget_hub_info.xml")
        assertTrue(continueInfo.contains("appwidget-provider") && continueInfo.contains("resizeMode") && continueInfo.contains("previewImage"))
        assertTrue(hubInfo.contains("appwidget-provider") && hubInfo.contains("resizeMode") && hubInfo.contains("previewImage"))
        assertTrue(source("src/main/res/values-night/colors.xml",
            "app/src/main/res/values-night/colors.xml", "../app/src/main/res/values-night/colors.xml")
            .contains("widget_bg"))
        assertNotNull(source("src/main/res/layout/widget_continue.xml",
            "app/src/main/res/layout/widget_continue.xml", "../app/src/main/res/layout/widget_continue.xml"))
        assertNotNull(source("src/main/res/layout/widget_hub.xml",
            "app/src/main/res/layout/widget_hub.xml", "../app/src/main/res/layout/widget_hub.xml"))
    }
}
