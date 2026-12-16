package cn.liuguang.cinema

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.ui.MovieMotor
import com.os.widget.SecurityPasteView
import org.junit.*
import org.junit.Assert.*

class SystemPickerTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun report(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    private fun checkPicker(vararg expected: String) {
        val access = runner.uiAutomation
        var owner = ""
        ui.waitUntil(10000) {
            owner = access.rootInActiveWindow?.packageName?.toString().orEmpty()
            expected.any(owner::contains)
        }
        report("system chooser = $owner")
        check(access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        ui.waitUntil(13000) { access.rootInActiveWindow?.packageName?.toString() == ui.activity.packageName }
    }

    @Test fun launchAndCancelBoth() {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 33 && InstrumentationRegistry.getArguments().getString("systemPicker") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val model = ui.activity.model
        ui.waitUntil(18000) { model.ready }
        check(model.catalog.entries.value.isEmpty())
        ui.runOnIdle {
            val secure = Build.VERSION.SDK_INT >= 36 && SecurityPasteView(ui.activity).securityWidgetAvailable()
            report("SDK=${Build.VERSION.SDK_INT} secureWidget=$secure motor=${MovieMotor(ui.activity).mode}")
            model.go(Screen.Sources)
        }
        ui.onNodeWithText("本地文件").assertIsDisplayed().performClick()
        checkPicker("documentsui")
        ui.runOnIdle { assertTrue(model.catalog.entries.value.isEmpty()); model.go(Screen.Mine) }
        ui.onNodeWithContentDescription("放映室背景").assertIsDisplayed().performClick()
        ui.onNodeWithText("选择照片").assertIsDisplayed().performClick()
        checkPicker("providers.media","photopicker","documentsui")
        ui.runOnIdle { assertEquals(Screen.Mine,model.screen) }
    }
}
