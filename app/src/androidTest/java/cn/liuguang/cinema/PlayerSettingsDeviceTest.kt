package cn.liuguang.cinema

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.player.PlaybackOptions
import cn.liuguang.cinema.data.Site
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.player.PlaybackService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Use the settings page as a user would with a fresh phone profile. */
class PlayerSettingsDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val settings = PlaybackTestSettings()

    private fun isolatedModel(): CinemaModel {
        assumeTrue(InstrumentationRegistry.getArguments().getString("videoMenu") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val model = ui.activity.model
        ui.waitUntil(16000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        return model
    }

    @Test fun searchConcurrencyAppearsWhenSearchingSettingsAndSavesOnlyValidValues() {
        val model = isolatedModel()
        ui.runOnIdle {
            settings.set(model.store, SearchSettings.KEY to "8")
            model.go(Screen.Settings)
        }
        ui.onNodeWithTag("settings-filter").performTextReplacement("搜索")
        val field = ui.onNodeWithTag("search-concurrency")
        field.performScrollTo().assertIsDisplayed().performTextReplacement("32")
        ui.waitForIdle()
        assertEquals("32", model.store.string(SearchSettings.KEY))
        field.performTextReplacement("36")
        ui.waitForIdle()
        assertEquals("36", model.store.string(SearchSettings.KEY))
        field.performTextReplacement("37")
        ui.onNodeWithText("请输入 1 到 36").assertExists()
        assertEquals("36", model.store.string(SearchSettings.KEY))
        ui.onNodeWithText("8 路").performScrollTo().performClick()
        ui.waitForIdle()
        assertEquals("8", model.store.string(SearchSettings.KEY))
        // On small displays the IME and the error text can evict the first lazy item.
        ui.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-filter"))
        ui.onNodeWithTag("settings-filter").performScrollTo().assertIsDisplayed().performTextReplacement("线程")
        ui.onNodeWithTag("search-concurrency").assertExists()
    }

    @Test fun playingShareWithoutAnAccountOpensAuthorizationWithoutChangingPage() {
        val model = isolatedModel()
        ui.runOnIdle {
            settings.set(model.store,"private" to false,"accounts" to org.json.JSONArray())
            model.play(cn.liuguang.cinema.data.Playback(cn.liuguang.cinema.data.singleFilm("合成分享","https://pan.quark.cn/s/abc12345","direct")))
        }
        ui.waitUntil(5000) { model.shareInput != null && model.shareNeedsLogin }
        ui.onNodeWithText("用夸克授权").assertExists()
        assertEquals(Screen.Home,model.screen)
        ui.onNodeWithContentDescription("返回").performClick()
        ui.waitForIdle()
        assertNotNull(model.shareInput)
        ui.runOnIdle { model.shareInput = null; model.shareNeedsLogin = false }
    }
    @Test fun initialSpiderResponseRendersWithoutCallingTheUnregisteredSpiderAndOpensAuthorizationInPlace() {
        val model = isolatedModel()
        val repo = kotlinx.coroutines.runBlocking {
            model.catalog.import("file:qr-test", """{"sites":[{"key":"qr","name":"夸克扫码","type":1,"api":"https://example.org/catalog"}]}""").entries.single()
        }
        try {
            val site = repo.sites.single()
            ui.runOnIdle {
                model.openSpiderAction(site, "夸克扫码", """{"type":"qrcode","msg":"one-use-demo-code","title":"夸克扫码"}""")
            }
            ui.waitUntil(8_000L) {
                ui.onAllNodesWithContentDescription("站点二维码").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithContentDescription("站点二维码").assertIsDisplayed()
            ui.onNodeWithText("使用内置夸克网盘授权").performScrollTo().performClick()
            ui.onNodeWithText("用夸克授权").assertExists()
            assertEquals(Screen.Home, model.screen)
            assertNotNull(model.spiderAction)
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithText("使用内置夸克网盘授权").assertExists()
            ui.runOnIdle { model.dismissSpiderAction() }
            ui.onNodeWithText("使用内置夸克网盘授权").assertDoesNotExist()
        } finally {
            ui.runOnIdle { model.dismissSpiderAction() }
            kotlinx.coroutines.runBlocking { model.catalog.remove(repo) }
        }
    }

    @Test fun timeRailOnlySeeksOnRelease() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("media") == "1")
        val model = isolatedModel()
        settings.set(model.store,"private" to true,"engine" to "exo","intro" to 0,"outro" to 0)
        val url = "http://10.0.2.2:41791/normal/${java.util.UUID.randomUUID().toString().take(8)}/cinema.mp4"
        val item = Playback(singleFilm("进度预览",url,"ephemeral:test"))
        val rail = ui.onNodeWithTag("playback-time")
        fun progress() = rail.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        fun drag() {
            rail.performTouchInput {
                down(center)
                moveTo(Offset(width*.61f,center.y))
                moveTo(Offset(width*.78f,center.y))
            }
            ui.waitForIdle()
        }
        try {
            ui.runOnIdle { model.play(item) }
            ui.waitUntil(20000) {
                var ready = false
                ui.runOnUiThread {
                    val service = PlaybackService.instance.value
                    if (service?.current?.episode?.url == url && service.player.isCurrentMediaItemSeekable &&
                        service.player.currentPosition >= 200 && service.player.duration > 2000) {
                        service.player.pause()
                        ready = true
                    }
                }
                ready
            }
            val player = ui.runOnIdle { requireNotNull(PlaybackService.instance.value).player }
            ui.waitUntil(5000) {
                ui.onAllNodes(hasTestTag("playback-time") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            val before = ui.runOnIdle { player.currentPosition }
            rail.assertIsDisplayed().assertIsEnabled()
            drag()
            assertTrue(progress() > .55f)
            ui.runOnIdle { assertEquals(before,player.currentPosition) }
            rail.performTouchInput { cancel() }
            ui.waitForIdle()
            assertTrue(progress() < .3f)
            ui.runOnIdle { assertEquals(before,player.currentPosition) }
            drag()
            val preview = progress()
            assertTrue(preview > .55f)
            rail.performTouchInput { up() }
            ui.runOnIdle {
                assertEquals(preview,player.currentPosition.toFloat()/player.duration,.025f)
            }
        } finally {
            ui.runOnUiThread {
                model.playback = null
                model.playingVisible = false
                if (model.screen == Screen.Player) model.back()
                PlaybackService.instance.value?.end()
            }
        }
    }

    @Test fun chooseAndDismiss() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("videoMenu") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val model=ui.activity.model
        ui.waitUntil(16000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val store=model.store
        assertFalse(PlaybackOptions.read(store).restoreColor)
        ui.runOnIdle {
            settings.set(store,"decoder" to "hardware","restoreColor" to false,"clarity" to false)
            model.go(Screen.PlayerSettings)
        }
        ui.waitForIdle()
        ui.onNodeWithText("解码方式").performScrollTo().performClick()
        ui.onNodeWithText("软解").performScrollTo().performClick()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        assertEquals("soft",PlaybackOptions.read(store).decoder)
        ui.onNodeWithTag("topic-PlayerSettings-picture").performClick()
        ui.onNodeWithText("渲染方式").performScrollTo().performClick()
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        val tone=ui.onNodeWithTag("picture-restoreColor")
        tone.performScrollTo().assertIsOff().performClick()
        tone.assertIsOn()
        assertTrue(PlaybackOptions.read(store).restoreColor)
        ui.onNodeWithTag("picture-clarity").performScrollTo().assertIsOff().performClick()
        assertTrue(PlaybackOptions.read(store).clarity)
        tone.performScrollTo().performClick()
        assertFalse(PlaybackOptions.read(store).restoreColor)
        ui.onNodeWithContentDescription("返回").performClick()
        ui.waitUntil(3200) { model.screen==Screen.Home }
        ui.onNodeWithTag("vod-empty").assertIsDisplayed()
    }
}
