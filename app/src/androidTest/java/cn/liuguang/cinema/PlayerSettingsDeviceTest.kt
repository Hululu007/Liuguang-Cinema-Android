package cn.liuguang.cinema

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.player.PlaybackOptions
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Use the settings page as a user would with a fresh phone profile. */
class PlayerSettingsDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val settings = PlaybackTestSettings()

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
