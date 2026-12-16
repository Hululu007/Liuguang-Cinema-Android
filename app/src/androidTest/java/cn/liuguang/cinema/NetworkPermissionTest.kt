package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.LocalNetwork
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** This permission exercise is restricted to a disposable SDK emulator and the debug package. */
class NetworkPermissionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun report(s: String) = runner.sendStatus(0, Bundle().apply { putString("stream","\nQA $s\n") })

    private fun choose(grant: Boolean) {
        ui.onNodeWithText("允许访问局域网").performScrollTo().performClick()
        val controller = runner.uiAutomation
        val button = if (grant) "permission_allow_button" else "permission_deny_button"
        var owner = ""
        var found: AccessibilityNodeInfo? = null
        try {
            ui.waitUntil(8000) {
                val window = controller.rootInActiveWindow ?: return@waitUntil false
                owner = window.packageName.toString()
                if (owner !in setOf("com.android.permissioncontroller","com.google.android.permissioncontroller"))
                    return@waitUntil false
                found = window.findAccessibilityNodeInfosByViewId("$owner:id/$button").singleOrNull()
                found != null
            }
        } finally { report("dialog=$owner requested=$button") }
        check(checkNotNull(found).performAction(AccessibilityNodeInfo.ACTION_CLICK))
        ui.waitUntil(8000) { controller.rootInActiveWindow?.packageName == ui.activity.packageName }
        ui.waitForIdle()
        assertEquals(grant, LocalNetwork.allowed(ui.activity))
    }

    @Test fun denyCastThenAllowPairing() {
        assumeTrue(Build.VERSION.SDK_INT >= 37 && InstrumentationRegistry.getArguments().getString("localNetwork") == "1")
        check(BuildConfig.DEBUG && Build.FINGERPRINT.contains("sdk") && ui.activity.packageName.endsWith(".debug"))
        val model = ui.activity.model
        ui.waitUntil(16000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        assertFalse(LocalNetwork.allowed(ui.activity))
        ui.runOnIdle { model.go(Screen.Cast) }
        choose(false)
        ui.onNodeWithText("打开应用设置").assertExists()
        ui.runOnIdle { model.back(); model.go(Screen.Link) }
        choose(true)
        ui.onNodeWithText("扫描电脑配对码").assertIsEnabled()
        assertFalse(model.store.flag("link.enabled"))
        ui.runOnIdle { model.back(); model.go(Screen.Home); model.importSource("http://10.0.2.2:41792/box.json") }
        ui.waitUntil(16000) { model.selected?.key == "local-0" && model.page.current.films.size >= 12 && !model.page.loading }
        report("denied then allowed, films=${model.page.current.films.size}")
    }
}
