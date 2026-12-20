package cn.liuguang.cinema

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.SiteCookieCall
import cn.liuguang.cinema.catalog.SiteCookiePolicy
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit account-owner run in the local sign-in package only. No catalog
 * code or URLs, no account selection changes, no writes to the drive. Never
 * emit request data, file information, provider text or exceptions. */
class DriveReuseDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun reportStatus(message: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    }
    private fun report(provider: Provider, result: String) {
        reportStatus("provider=${provider.name} result=$result")
    }

    /** Read existing consent metadata only. No import, prune, token renewal,
     * third party call, playback, or mutation of the persistent catalog. */
    @Test fun existingComponentSummary() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyComponentGrants") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val store = Vault(app)
        check(!store.flag("private")) { "Account checks are disabled in private mode" }
        val catalog = Catalog(app,store)
        try {
            // Catalog.load() also prunes unused components. A read-only check
            // must never run maintenance on an account-bearing install.
            catalog.entries.value = store.array("repos").objects().map(Repository::restore)
            val approved = catalog.sites().filter { catalog.siteGrant(it) != null }
            val sites = approved.filter { SiteAccounts.canShare(it) }
            val scripts = approved.filter { it.script }
            val policy = catalog.siteAccounts
            reportStatus("savedRepositories=${catalog.entries.value.size} approvedNativeSites=${sites.size} approvedScriptSites=${scripts.size}")
            for (service in LoginSite.entries) {
                val connected = policy.label(service).isNotBlank()
                val states = sites.groupingBy { policy.status(it,service) }.eachCount()
                val shared = states[SiteAccess.SHARED] ?: 0
                val delegated = states[SiteAccess.LINKED] ?: 0
                val changed = states[SiteAccess.CHANGED] ?: 0
                val scriptDelegated = scripts.count { policy.status(it,service) == SiteAccess.LINKED }
                reportStatus("service=${service.name} signedIn=$connected shared=$shared delegated=$delegated changed=$changed scriptDelegated=$scriptDelegated")
            }
        } catch (_: Exception) { throw AssertionError("Unable to inspect component grants") }
        finally { catalog.dispose() }
    }

    /** No repository code is invoked. Validate the host side of at most one
     * pre-existing permission per service and access type. A SHARED value stays
     * inside this process. A LINKED request reaches only the provider API. */
    @Test fun existingComponentPreferences() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyMappedAccounts") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val store = Vault(app)
        check(!store.flag("private"))
        val catalog = Catalog(app,store)
        val policy = catalog.siteAccounts
        var tested = 0
        var verified = 0
        try {
            catalog.entries.value = store.array("repos").objects().map(Repository::restore)
            val bindings = catalog.sites().filter { SiteAccounts.canShare(it) }.flatMap { site ->
                catalog.siteGrant(site)?.let { policy.bindings(site,it) }.orEmpty()
            }.distinctBy { it.login to policy.live(it) }
            for (binding in bindings) {
                val service = binding.login
                val mode = policy.live(binding)
                if (mode != SiteAccess.SHARED && mode != SiteAccess.LINKED) continue
                tested++
                val result = try {
                    val call = SiteCookieCall(policy,store,listOf(binding),false,false,"")
                    val field = if (service == LoginSite.ALI) "ali_access_token" else service.name.lowercase()+"_cookie"
                    val value = call.access(field,false,"")
                    if (mode == SiteAccess.SHARED) {
                        val expected = if (service == LoginSite.BILI) "SESSDATA="+store.string("bili.session")
                            else CloudCredentials.preferred(store,requireNotNull(service.provider))?.secret
                        if (value.isNotBlank() && value == expected && !value.hasSiteMarker()) "local-match" else "unavailable"
                    } else runBlocking {
                        check(SiteCookiePolicy.reference(value) == binding.marker)
                        val address = when (service) {
                            LoginSite.BILI -> "https://api.bilibili.com/x/web-interface/nav"
                            LoginSite.QUARK -> "https://pan.quark.cn/account/info"
                            LoginSite.UC -> "https://drive.uc.cn/account/info"
                            LoginSite.BAIDU -> "https://pan.baidu.com/rest/2.0/xpan/nas?method=uinfo"
                            else -> error("No delegated API")
                        }
                        val doc = JSONObject(withTimeout(22_000L) { call.exchange("GET",address,value,null) }.text())
                        val data = doc.optJSONObject("data") ?: doc.optJSONObject("result") ?: doc
                        val confirmed = when (service) {
                            LoginSite.BILI -> data.optBoolean("isLogin") && data.optLong("mid") > 0 &&
                                data.optLong("mid") == BiliClient.profile(store)?.id
                            LoginSite.BAIDU -> baiduIdentity(doc,"").userId.isNotBlank()
                            else -> accountInfoIdentity(doc,"").userId.isNotBlank()
                        }
                        when {
                            !DrivePlayerReply.successful(doc) -> "refused"
                            confirmed && policy.live(binding) == mode -> "identity-ok"
                            else -> "identity-unverified"
                        }
                    }
                } catch (_: TimeoutCancellationException) { "timeout" }
                  catch (e: CancellationException) { throw e }
                  catch (_: java.io.IOException) { "transport" }
                  catch (_: Exception) { "unavailable" }
                reportStatus("service=${service.name} mode=${mode.name} preference=$result")
                if (result in setOf("local-match","identity-ok")) verified++
            }
        } finally { catalog.dispose() }
        reportStatus("existingBindings=$tested verifiedBindings=$verified")
        assumeTrue("No existing eligible permissions",tested > 0)
        check(verified == tested) { "Some existing account permissions were unavailable" }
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

    /** Verify the shape and ownership of a first-party drive list without
     * selecting a new space, listing its files, or revealing drive names. */
    @Test fun aliPersonalSpaceDiscovery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyAliSpaces") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val store = CinemaData.localVault(app)
        check(!store.flag("private"))
        val owner = requireNotNull(CloudCredentials.preferred(store,Provider.ALI))
        check(owner.aliWeb && owner.expiresAt > System.currentTimeMillis()+60_000L)
        val revision = store.siteAccountRevision.value
        fun active() = revision == store.siteAccountRevision.value && !store.flag("private") &&
            owner.expiresAt > System.currentTimeMillis() && CloudCredentials.preferred(store,Provider.ALI) == owner
        var status = 0
        var phase = "profile"
        try {
            runBlocking {
                withTimeout(45_000L) {
                    suspend fun read(endpoint: String): JSONObject {
                        val result = cn.liuguang.cinema.catalog.ControlledDriveSample.exchange(
                            LoginSite.ALI,endpoint,"{}".toByteArray(),::active,{ owner.secret },{ status = it })
                        return JSONObject(result.text())
                    }
                    val confirmed = AliSpaces.verified(owner,read(AliSession.url(owner,"profile")))
                    val tag = requireNotNull(confirmed.aliSpaces).ownerTag
                    check(tag.isNotEmpty())
                    phase = "drives"
                    val layers = AliSpaces.envelope(read("https://api.alipan.com/v2/drive/list_my_drives"))
                    val items = requireNotNull(layers.singleOrNull { it.has("items") }?.optJSONArray("items"))
                    check(items.length() in 1..100)
                    val more = AliSpaces.value(layers,"next_marker","nextMarker",identifier=false).isNotEmpty()
                    reportStatus("provider=ALI list=true items=${items.length()} more=$more")
                    for (i in 0 until items.length()) {
                        val row = items.getJSONObject(i)
                        val id = AliSpaces.value(listOf(row),"drive_id","driveId")
                        val mine = row.text("owner_type") == "user" && row.text("owner").sha256() == tag
                        val kind = row.text("drive_type").takeIf { it in setOf("normal","resource","backup","album") } ?: "other"
                        val category = row.text("category").takeIf { it in setOf("normal","resource","backup","album") } ?: "other"
                        reportStatus("provider=ALI index=$i valid=${AliSpaces.valid(id)} known=${id in AliSpaces.ids(confirmed)} " +
                            "mine=$mine type=$kind category=$category default=${row.optBoolean("is_default")}")
                    }
                    check(active())
                }
            }
        } catch (_: Exception) { throw AssertionError("Personal drive probe failed during $phase http=$status") }
    }

    @Test fun officialDirectoryWithExistingSession() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyLocalDrives") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val store = CinemaData.localVault(app)
        check(!store.flag("private")) { "Drive use is disabled in private mode" }
        val providers = listOf(Provider.ALI,Provider.QUARK,Provider.BAIDU,Provider.UC)
            .filter { args.getString("drive")?.let { name -> it.name == name } ?: true }
        check(providers.isNotEmpty())
        var verified = 0
        runBlocking {
            for (provider in providers) {
                val result = try {
                    withTimeout(if (provider == Provider.ALI) 85_000L else 38_000L) {
                        val account = CloudCredentials.preferred(store,provider) ?: return@withTimeout "missing"
                        if (account.type != provider || !CloudCredentials.saved(store,provider))
                            return@withTimeout "incomplete"
                        val transport = if (provider == Provider.ALI && args.getString("verifyAliEnvelope") == "1")
                            LoginTransport { request ->
                                val response = officialLogin.exchange(request)
                                if (!response.first && request.url.encodedPath == "/v2/account/token") {
                                    val payload = runCatching { parseLoginJson(response.second.text()) }.getOrNull()
                                    val parts = listOfNotNull(payload,payload?.optJSONObject("data"))
                                    val enabled = parts.any { it.text("status") == "enabled" }
                                    val issued = parts.any { it.text("access_token").isNotBlank() || it.text("accessToken").isNotBlank() }
                                    reportStatus("provider=ALI refresh=true enabled=$enabled issued=$issued")
                                }
                                response
                            } else officialLogin
                        val owner = AliSession.active(account,store,transport)
                        val version = store.siteAccountRevision.value
                        fun active() = !store.flag("private") && version == store.siteAccountRevision.value &&
                            CloudCredentials.preferred(store,provider) == owner
                        if (!active()) return@withTimeout "changed"
                        val root = Servers.folder(owner,store=store)
                        ensureActive()
                        if (!active()) return@withTimeout "changed"
                        val roots = if (provider == Provider.ALI) root.items.filter(AliSpaces::isRoot) else emptyList()
                        if (roots.isEmpty()) {
                            reportStatus("provider=${provider.name} spaces=1 physical=true empty=${root.items.isEmpty()} more=${root.next.isNotEmpty()}")
                        } else {
                            check(roots.size in 2..3 && roots.size == root.items.size && root.next.isEmpty() &&
                                roots.distinctBy { it.id }.size == roots.size)
                            reportStatus("provider=ALI spaces=${roots.size} physical=false")
                            for ((index,space) in roots.withIndex()) {
                                if (!active()) return@withTimeout "changed"
                                reportStatus("provider=ALI space=${index+1} stage=directory")
                                val page = Servers.folder(owner,path=space.id,store=store)
                                ensureActive()
                                if (!active()) return@withTimeout "changed"
                                check(page.items.none(AliSpaces::isRoot))
                                reportStatus("provider=ALI space=${index+1} physical=true empty=${page.items.isEmpty()} more=${page.next.isNotEmpty()}")
                            }
                        }
                        "directory-ok"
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
