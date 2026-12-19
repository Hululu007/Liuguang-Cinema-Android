package cn.liuguang.cinema

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opens a real second process through the visible player menu. No user media or apps. */
class ExternalPlayerDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val settings = PlaybackTestSettings()
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun handOffOneVideo() {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && InstrumentationRegistry.getArguments().getString("picture")=="1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val model=ui.activity.model
        ui.waitUntil(14000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val sample=File(app.getExternalFilesDir(null),"picture/detail.mp4")
        require(sample.length()>10_000)
        val resolver=app.contentResolver
        val values=ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME,"lg-qa-${UUID.randomUUID()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE,"video/mp4")
            put(MediaStore.Video.Media.IS_PENDING,1)
        }
        val uri=checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { output -> sample.inputStream().use { it.copyTo(output) } }
            check(resolver.update(uri,ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING,0) },null,null)==1)
            ui.runOnIdle {
                settings.set(model.store,"private" to true,"engine" to "exo","speed" to "1.0",
                    "backgroundMode" to "pip","decoder" to "soft")
                model.play(Playback(singleFilm("测试交接",uri.toString())))
            }
            ui.waitUntil(15000) { ui.runOnUiThread {
                PlaybackService.instance.value?.player?.let { it.isPlaying && it.currentPosition>250 } == true
            } }
            val engine=ui.runOnUiThread { checkNotNull(PlaybackService.instance.value) }
            ui.onNodeWithContentDescription("更多播放选项").assertIsDisplayed().performClick()
            ui.waitForIdle()
            ui.onNodeWithTag("shortcut-Tools").performScrollTo().performClick()
            val external = hasText("外部播放器")
            ui.onNodeWithTag("playback-options").performScrollToNode(external)
            ui.onNode(external).assertIsDisplayed().performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("校验媒体交接").fetchSemanticsNodes().size == 1 }
            ui.onNodeWithText("校验媒体交接").performScrollTo().assertIsDisplayed().performClick()
            val automation=runner.uiAutomation
            ui.waitUntil(5500) {
                automation.rootInActiveWindow?.let { root ->
                    root.packageName == app.packageName+".test" &&
                        root.findAccessibilityNodeInfosByText("QA PASS").isNotEmpty()
                } == true
            }
            val mark=ui.runOnUiThread {
                assertFalse(engine.player.playWhenReady)
                assertFalse(ui.activity.isInPictureInPictureMode)
                engine.player.currentPosition
            }
            assertTrue(mark>0)
            assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            ui.waitUntil(5200) { automation.rootInActiveWindow?.packageName == app.packageName }
            ui.runOnIdle {
                assertSame(engine,PlaybackService.instance.value)
                assertFalse(engine.player.playWhenReady)
                assertTrue(kotlin.math.abs(engine.player.currentPosition-mark)<180)
            }
        } finally {
            ui.runOnUiThread {
                model.apply { playback=null; playingVisible=false; if (screen==Screen.Player) back() }
                PlaybackService.instance.value?.end()
            }
            check(resolver.delete(uri,null,null)==1)
        }
    }
}
