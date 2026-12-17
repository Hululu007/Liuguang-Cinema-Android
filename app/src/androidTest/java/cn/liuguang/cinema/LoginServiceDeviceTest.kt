package cn.liuguang.cinema

import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in. Ask first-party endpoints for a new code and check its unapproved state.
 * No image, secret, QR text, path parameters or member information leaves memory. */
class LoginServiceDeviceTest {
    @Test fun anonymousCodes() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("anonymousLogin") == "1")
        check(BuildConfig.DEBUG && InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".debug"))
        val previous = Net.lookup.provider
        try {
            args.getString("loginDns")?.let { Net.lookup.configure(it) }
            val errors = mutableListOf<String>()
            runBlocking {
                for (site in LoginSite.entries) {
                    if (args.getString("singleSite")?.let { it != site.name } == true) continue
                    var phase = "create"
                    try {
                        val login = LoginSession(site,readPng = { bytes ->
                            val text = QrReader.loginPng(bytes)
                            text.toHttpUrlOrNull()?.let { u ->
                                val fields = u.queryParameterNames.filter { it.matches(Regex("[a-zA-Z_]{1,22}")) }
                                println("QA $site official PNG ${u.host} ${u.encodedPath.takeIf { it.matches(Regex("[a-zA-Z/]{1,16}")) }} $fields")
                            }
                            text
                        })
                        val challenge = login.start()
                        phase = "poll"
                        val step = login.poll()
                        check(step == LoginStep.Waiting)
                        println("QA $site pending · validated link ${challenge.content.isNotBlank()}")
                        check(challenge.content.isNotBlank())
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        val where = failure.stackTrace.firstOrNull { it.fileName == "LoginSession.kt" || it.fileName == "LoginCode.kt" }
                        errors += "$site $phase ${failure.javaClass.simpleName} ${where?.fileName} ${where?.lineNumber}"
                    }
                }
            }
            check(errors.isEmpty()) { errors.joinToString() }
        } finally { Net.lookup.configure(previous) }
    }
}
