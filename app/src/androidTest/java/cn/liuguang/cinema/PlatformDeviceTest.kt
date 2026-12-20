package cn.liuguang.cinema

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.LoginCode
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.ui.Handoff
import cn.liuguang.cinema.ui.clients
import cn.liuguang.cinema.ui.deliver
import cn.liuguang.cinema.widget.CinemaWidgets
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/** Verifies HyperOS / native Android integration, notifications, widgets and installed drive handoffs without mutating user apps. */
class PlatformDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun systemProfileFocusNotificationAndWidgets() {
        val profile = SystemIntegration.profile(app)
        assertTrue(profile.osLabel.isNotBlank())
        assertEquals(Build.VERSION.SDK_INT, profile.sdk)
        val focus = SystemIntegration.focusAllowed(app)
        val promoted = SystemIntegration.promotedAllowed(app)
        val perms = SystemIntegration.permissions(app)
        assertEquals(12, perms.size)
        Log.i("PlatformQA", "profile=${profile.osLabel} hyper=${profile.hyperOs} sdk=${profile.sdk} focus=$focus promoted=$promoted")
        if (SystemIntegration.isXiaomi(app)) {
            val raw = runCatching {
                val extras = Bundle().apply {
                    putString("param_pkg", app.packageName)
                    putString("package", app.packageName)
                    putString("permName", "miui.focus.permission")
                }
                app.contentResolver.call(Uri.parse("content://miui.statusbar.notification.public"), "canShowFocus", null, extras)
            }.getOrNull()
            Log.i("PlatformQA", "rawFocusKeys=${raw?.keySet()?.joinToString()} rawFocus=$raw")
        }
        NotificationChannels.ensure(app)
        val builder = Notification.Builder(app, NotificationChannels.LIVE_ISLAND)
            .setContentTitle("流光影院测试")
            .setContentText("实时焦点与通知自检")
            .setSmallIcon(R.drawable.notification)
            .setOngoing(true)
        FocusIslandNotifier.apply(app, builder,
            FocusIslandNotifier.downloadPayload("自检影片", 30_000L, 120_000L, false),
            useProgressStyle = true)
        val notification = builder.build()
        assertNotNull(notification.extras.getString("miui.focus.param"))
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.notify(41999, notification)
        nm.cancel(41999)
        CinemaWidgets.updateAll(app)
    }

    @Test fun installedOfficialClientsDryRunResolution() {
        val pm = app.packageManager
        val links = mapOf(
            LoginSite.ALI to "https://passport.aliyundrive.com/qrcodeCheck.htm?lgToken=dryrun",
            LoginSite.QUARK to "https://su.quark.cn/4_eMHBJ?client_id=386&token=dryrun",
            LoginSite.UC to "https://su.uc.cn/1_n0ZCv?client_id=381&token=dryrun",
            LoginSite.BAIDU to "https://wappass.baidu.com/wp/?qrlogin=&sign=dryrun",
            LoginSite.BILI to "https://account.bilibili.com/h5/account-h5/auth/scan-web?callback=close&qrcode_key=dryrun"
        )
        for (site in LoginSite.entries) {
            val url = links.getValue(site)
            val challenge = LoginCode.create(site, url, "dryrun")
            for (client in site.clients()) {
                val installed = runCatching { pm.getPackageInfo(client.id, 0) }.isSuccess
                if (!installed) continue
                @Suppress("DEPRECATION")
                val digests = runCatching {
                    if (Build.VERSION.SDK_INT >= 28) {
                        pm.getPackageInfo(client.id, PackageManager.GET_SIGNING_CERTIFICATES)
                            .signingInfo?.signingCertificateHistory
                    } else {
                        pm.getPackageInfo(client.id, PackageManager.GET_SIGNATURES).signatures
                    }?.map { sig ->
                        MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                            .joinToString("") { "%02x".format(it) }
                    }.orEmpty()
                }.getOrDefault(emptyList())
                val trusted = digests.any { it in client.publishers }
                var resolved: Intent? = null
                val handoff = challenge.deliver({ it.id == client.id && trusted }, { intent ->
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                        .firstOrNull { it.activityInfo?.let { info ->
                            info.packageName == intent.`package` && info.exported && info.enabled && info.applicationInfo.enabled
                        } == true }?.activityInfo?.let { ComponentName(it.packageName, it.name) }
                }) { resolved = it }
                Log.i("PlatformQA", "site=${site.name} pkg=${client.id} trusted=$trusted handoff=$handoff target=${resolved?.component} uri=${resolved?.data?.scheme} digests=$digests")
                assertTrue("Installed official client ${client.id} failed trust check; digests=$digests", trusted)
                if (site == LoginSite.UC || site == LoginSite.BAIDU) {
                    assertEquals(Handoff.UNSUPPORTED,handoff)
                    assertNull(resolved)
                    assertEquals(client.id,pm.getLaunchIntentForPackage(client.id)?.component?.packageName)
                } else if (site == LoginSite.ALI) {
                    // Official Aliyun Drive v6+ does not expose the passport confirmation page as an external deep link;
                    // UNSUPPORTED intentionally triggers album QR + scanner handoff in AuthorizationPage.
                    assertNotEquals("Trusted Aliyun client should not be reported as missing", Handoff.NO_APP, handoff)
                    resolved?.data?.let { uri ->
                        val host = uri.host
                        assertTrue("Unexpected Aliyun wrapper ${resolved?.data}",
                            uri.scheme == "https" && (host == "passport.alipan.com" || host == "passport.aliyundrive.com"))
                    }
                } else {
                    assertEquals("Installed official client ${client.id} failed deep-link resolution", Handoff.SENT, handoff)
                }
            }
        }
    }
}
