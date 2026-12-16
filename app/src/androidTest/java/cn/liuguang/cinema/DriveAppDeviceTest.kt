package cn.liuguang.cinema

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class DriveAppDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun restrictedLaunchTargetsAndCleanIntents() {
        for (provider in Provider.entries) {
            val targets = provider.clients()
            if (provider.server) { assertTrue(targets.isEmpty()); continue }
            for (expected in targets) {
                var sent: Intent? = null
                val result = provider.openClient({ app ->
                    if (app != expected) null else Intent().setComponent(ComponentName(app.id,"Test"))
                        .putExtra("ignore","discard").setData(Uri.parse("content://test/test"))
                }) { sent = it }
                assertEquals(expected,result)
                val intent = checkNotNull(sent)
                assertNull(intent.extras)
                assertNull(intent.clipData)
                if (expected.browser) {
                    assertEquals(Intent.ACTION_VIEW,intent.action)
                    assertEquals(provider.web,intent.dataString)
                    assertEquals(expected.id,intent.`package`)
                } else {
                    assertEquals(Intent.ACTION_MAIN,intent.action)
                    assertNull(intent.data)
                    assertEquals(expected.id,intent.component?.packageName)
                }
            }
            assertNull(provider.openClient({ Intent().setComponent(ComponentName("unrelated","Test")) }) { fail("unexpected launch") })
            assertTrue(provider.loginHost(Uri.parse(provider.web)))
            for (url in listOf(provider.web.replace("https:","http:"),"https://${provider.realm}.invalid/",
                "intent://login","https://name@${provider.realm}/","https://${provider.realm}:81/","javascript:alert(1)"))
                assertFalse(provider.loginHost(Uri.parse(url)))
        }
        assertEquals(listOf("com.quark.clouddrive","com.quark.browser"),Provider.QUARK.clients().map { it.id })
        var tries = 0
        val fallback = Provider.QUARK.openClient({ Intent().setComponent(ComponentName(it.id,"Test")) }) {
            if (tries++ == 0) throw android.content.ActivityNotFoundException()
        }
        assertEquals("com.quark.browser",fallback?.id)
    }

    @Test fun allDriveSheetsFallbackWithoutSavingAnAccount() {
        assumeTrue(BuildConfig.DEBUG && Build.FINGERPRINT.contains("sdk"))
        val model = ui.activity.model
        ui.waitUntil(12000) { model.ready }
        check(Account.read(model.store).isEmpty())
        ui.runOnIdle { model.go(Screen.Cloud) }
        for (provider in Provider.entries.filterNot { it.server }) {
            check(provider.clients().none { ui.activity.packageManager.getLaunchIntentForPackage(it.id) != null })
            ui.onNodeWithText(provider.label).performScrollTo().performClick()
            val app = if (provider == Provider.UC) "UC 浏览器" else provider.label
            ui.onNodeWithText("打开${app}登录").assertHasClickAction().performClick()
            ui.onNodeWithText("未找到",substring = true).assertIsDisplayed()
            ui.onNodeWithText(if (provider.browser) "打开官方登录页" else "前往开放平台").assertHasClickAction()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.waitForIdle()
            assertTrue(Account.read(model.store).isEmpty())
        }
    }
}
