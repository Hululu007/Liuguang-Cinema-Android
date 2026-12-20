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
    @Test fun restrictedLaunchTargetsAndCleanIntents() {
        val links = mapOf(LoginSite.ALI to "https://passport.aliyundrive.com/qrcodeCheck.htm?lgToken=test",
            LoginSite.QUARK to "https://su.quark.cn/4_eMHBJ?client_id=386&token=test",
            LoginSite.UC to "https://su.uc.cn/1_n0ZCv?client_id=381&token=test",
            LoginSite.BAIDU to "https://wappass.baidu.com/wp/?qrlogin=&sign=test",
            LoginSite.BILI to "https://account.bilibili.com/h5/account-h5/auth/scan-web?callback=close&qrcode_key=test")
        for (site in LoginSite.entries) {
            val url = links.getValue(site)
            val challenge = LoginCode.create(site,url,"test")
            for (expected in site.clients()) {
                assertTrue(expected.publishers.all { it.matches(Regex("[a-f0-9]{64}")) })
                if (site == LoginSite.BAIDU || site == LoginSite.UC) {
                    assertTrue(site.destinations(url).isEmpty())
                    assertEquals(Handoff.UNSUPPORTED,challenge.deliver({ it == expected },
                        { fail("scanner challenges must stay on the phone"); null }) { fail("unsafe direct launch") })
                    continue
                }
                var sent: Intent? = null
                val result = challenge.deliver({ it == expected },{ request ->
                    request.putExtra("ignore","discard").setData(Uri.parse("content://test/tmp"))
                    ComponentName(expected.id,"Authorization")
                }) { sent = it }
                assertEquals(Handoff.SENT,result)
                val actual = requireNotNull(sent)
                assertEquals(expected.id,actual.component?.packageName)
                assertEquals(expected.id,actual.`package`)
                assertEquals(Intent.ACTION_VIEW,actual.action)
                assertTrue("unexpected destination ${actual.data}", actual.data in site.destinations(url))
                assertEquals(0,actual.flags)
                assertNull(actual.clipData)
                assertNull(actual.extras)
            }
            assertEquals(Handoff.UNSUPPORTED,challenge.deliver({ true },{ ComponentName("unrelated","Test") }) { fail("foreign target") })
            assertEquals(Handoff.NO_APP,challenge.deliver({ false },{ fail(); null }) { fail("untrusted app") })
            assertEquals(Handoff.UNSUPPORTED,challenge.deliver({ true },{ null }) { fail("no homepage fallback") })
            site.provider?.let { provider ->
                assertTrue(provider.loginHost(Uri.parse(provider.web)))
                for (url in listOf("intent:bad","javascript:void(0)","https://${provider.realm}.invalid/",
                    "http://${provider.realm}/","https://user@${provider.realm}/","https://${provider.realm}:8000/"))
                    assertFalse(provider.loginHost(Uri.parse(url)))
            }
        }
    }

}

// Compose scenarios need a foreground emulator. Do not launch an activity to
// check the routing contract on a physical target.
class DriveAppPageDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun allDrivePagesCancelWithoutSavingAnAccount() {
        assumeTrue(BuildConfig.DEBUG && Build.FINGERPRINT.contains("sdk"))
        val model = ui.activity.model
        ui.waitUntil(12000) { model.ready }
        check(Account.read(model.store).isEmpty())
        ui.runOnIdle { model.go(Screen.Cloud) }
        for (provider in Provider.entries.filterNot { it.server }) {
            val site = LoginSite.of(provider)
            check(site.clients().none { ui.activity.packageManager.getLaunchIntentForPackage(it.id) != null })
            ui.onNodeWithText(provider.label).performScrollTo().performClick()
            ui.onNodeWithText("用${site.clientName}授权").assertHasClickAction()
            ui.onNodeWithText("刷新二维码").assertHasClickAction()
            ui.onNodeWithText(if (provider.browser) "网页登录" else "使用开放平台令牌").assertHasClickAction()
            ui.onNodeWithContentDescription("返回").performClick()
            ui.waitForIdle()
            assertTrue(Account.read(model.store).isEmpty())
        }
    }
}
