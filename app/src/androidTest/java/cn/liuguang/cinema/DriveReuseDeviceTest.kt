package cn.liuguang.cinema

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit account-owner run in the local sign-in package only. No catalog
 * code or URLs, no account selection changes, no writes to the drive. Never
 * emit request data, file information, provider text or exceptions. */
class DriveReuseDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun report(provider: Provider, result: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA provider=${provider.name} result=$result\n") })
    }

    @Test fun matchPublicBaiduFileWithExistingSession() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyLocalBaidu") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val sample = java.io.File(app.cacheDir,"drive-qa-public-baidu")
        val value = try {
            check(sample.isFile && sample.length() in 25..48)
            sample.readText()
        } finally {
            if (sample.exists()) check(sample.delete())
        }
        val fields = value.split('\n')
        check(fields.size == 2 && fields[0].matches(Regex("1[a-zA-Z0-9_-]{22}")) &&
            fields[1].matches(Regex("[1-9][0-9]{0,23}")))
        val episode = requireNotNull(CloudEpisode.parse(org.json.JSONObject()
            .put("surl",fields[0]).put("fs_id",fields[1]).toString(),Provider.BAIDU))
        val store = Vault(app)
        check(!store.flag("private"))
        val account = requireNotNull(CloudCredentials.preferred(store,Provider.BAIDU))
        var phase = "confirm"
        val result = runBlocking {
            try {
                withTimeoutOrNull(42_000L) {
                    val browser = ShareBrowser(episode.link,account,current={
                        !store.flag("private") && CloudCredentials.preferred(store,Provider.BAIDU)==account
                    },http=ShareTransport { url,headers,body ->
                        val target = java.net.URI(url)
                        check(body == null && target.scheme=="https" && target.host=="pan.baidu.com")
                        check(target.path == "/s/"+episode.link.id || target.path=="/share/list")
                        if (args.getString("diagnoseBaidu") != "1") {
                            Net.read(url,headers,limit=3*1024*1024,publicOnly=true,follow=false,singleAttempt=true)
                        } else {
                            val response = Net.exchange(url,headers=headers,limit=3*1024*1024,publicOnly=true,follow=false)
                            val text = response.text()
                            val destination = response.headers["Location"]?.let {
                                runCatching { target.resolve(it) }.getOrNull()
                            }
                            val label = when {
                                destination != null && destination.host!="pan.baidu.com" -> "foreign-redirect"
                                destination?.path == "/share/init" -> "init-redirect"
                                destination?.path == "/wap/init" -> "mobile-init"
                                destination?.path == "/wap/link" -> "mobile-share"
                                destination != null -> "same-redirect"
                                response.code !in 200..299 -> "http"
                                phase=="list" -> if (text.contains("\"list\"")) "listing" else "no-list"
                                text.contains("share_uk") && text.contains("shareid") -> "share-fields"
                                text.contains("shareid") -> "share-id"
                                text.contains("请输入提取码") -> "passcode"
                                text.contains("分享的文件已经被取消") || text.contains("分享已失效") ||
                                    text.contains("分享的文件已经被删除") -> "expired"
                                text.contains("安全验证") -> "verification"
                                else -> "other"
                            }
                            report(Provider.BAIDU,"response-"+label)
                            if (response.code !in 200..299) throw UserProblem("分享页需要确认")
                            response
                        }
                    })
                    browser.connect("")
                    phase = "list"
                    if (browser.open(episode).selection != null) "exact-file" else "no-match"
                } ?: "timeout"
            } catch (e: CancellationException) { throw e }
              catch (_: UserProblem) { "$phase-verification" }
              catch (_: java.io.IOException) { "$phase-network" }
              catch (_: Exception) { "$phase-invalid" }
        }
        report(Provider.BAIDU,result)
        check(result=="exact-file")
    }

    @Test fun officialDirectoryWithExistingSession() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyLocalDrives") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val store = Vault(app)
        check(!store.flag("private")) { "Drive use is disabled in private mode" }
        val providers = listOf(Provider.ALI,Provider.QUARK,Provider.BAIDU,Provider.UC)
            .filter { args.getString("drive")?.let { name -> it.name == name } ?: true }
        check(providers.isNotEmpty())
        var verified = 0
        runBlocking {
            for (provider in providers) {
                val result = try {
                    withTimeout(38_000L) {
                        val account = CloudCredentials.preferred(store,provider) ?: return@withTimeout "missing"
                        if (account.type != provider || !CloudCredentials.saved(store,provider))
                            return@withTimeout "incomplete"
                        Servers.folder(account,store=store)
                        ensureActive()
                        val current = CloudCredentials.preferred(store,provider)
                        if (current?.id != account.id) "changed" else "directory-ok"
                    }
                } catch (_: TimeoutCancellationException) { "timeout" }
                  catch (e: CancellationException) { throw e }
                  catch (_: java.net.SocketTimeoutException) { "timeout" }
                  catch (_: java.net.UnknownHostException) { "dns" }
                  catch (_: javax.net.ssl.SSLException) { "tls" }
                  catch (_: java.io.IOException) { "transport" }
                  catch (_: org.json.JSONException) { "format" }
                  catch (e: UserProblem) {
                      when {
                          "重新授权" in e.message.orEmpty() -> "authorize"
                          "权限" in e.message.orEmpty() -> "permission"
                          "频繁" in e.message.orEmpty() -> "limited"
                          else -> "service"
                      }
                  } catch (_: Exception) { "other" }
                report(provider,result)
                if (result == "directory-ok") verified++
            }
        }
        check(verified == providers.size) { "Some account-backed directories were unavailable" }
    }
}
