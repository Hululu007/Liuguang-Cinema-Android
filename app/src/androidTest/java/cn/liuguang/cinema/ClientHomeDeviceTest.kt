package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The dedicated account-free install must be started from the host, just like
 * a user returning from the launcher. Never read any text in another app. */
class ClientHomeDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private fun report(value: String) =
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $value\n") })

    private suspend fun foreground() {
        report("foreground-request")
        withTimeout(20000) { while (!DirectoryForeground.available()) delay(100) }
        report("foreground-ready")
    }

    @Test fun verifiedClientAndReturn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyClientHome") == "1")
        check(BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29 && app.packageName == "cn.liuguang.cinema.sitelinkqa.debug")
        val site = listOf(LoginSite.UC,LoginSite.BAIDU).single { it.name == args.getString("service") }
        val client = checkNotNull(site.installedClient(app))
        var phase = "foreground"
        val temporary = QrAlbum.Temporary(app)
        var image: Uri? = null
        try {
            runBlocking {
                foreground()
                phase = "ticket"
                val original = LoginSession(site)
                val challenge = withTimeout(40000) { original.start() }
                check(!challenge.directAvailable(app))
                phase = "save"
                val uri = temporary.prepare(challenge,"qa-client",reuse=true)
                image = uri
                val actual = QrReader.readImage(app,uri)
                check(!actual.isNullOrEmpty() && (challenge.content.isBlank() || actual == challenge.content))
                check(temporary.prepare(challenge,"qa-client",reuse=true) == uri)
                report("route service=$site saved=true reused=true")
                phase = "launcher"
                check(DirectoryForeground.available())
                check(site.openScannerOrClient(app))
                fun visible() = runner.uiAutomation.rootInActiveWindow?.packageName?.toString() == client
                withTimeout(15000) { while (!visible()) delay(250) }
                delay(4000)
                check(visible() && !DirectoryForeground.available())
                report("route service=$site verifiedHome=true foregroundMs=4000")
                phase = "return"
                foreground()
                phase = "poll"
                val state = withTimeout(40000) { original.poll() }
                check(state == LoginStep.Waiting || state == LoginStep.Scanned)
                report("route service=$site returned=true pending=true")
            }
        } catch (_: Exception) { throw AssertionError("Client round trip failed during $phase") }
        finally {
            temporary.close()
            image?.let { uri ->
                fun exists() = app.contentResolver.query(uri,arrayOf("_id"),null,null,null)?.use { it.moveToFirst() } == true
                try {
                    runBlocking { withTimeout(10000) { while (exists()) delay(100) } }
                    report("route service=$site cleaned=true")
                } finally {
                    if (exists()) app.contentResolver.delete(uri,null,null)
                }
            }
        }
    }
}
