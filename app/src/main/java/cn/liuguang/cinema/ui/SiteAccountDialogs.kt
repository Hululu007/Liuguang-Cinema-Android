package cn.liuguang.cinema.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*

/** Keep permission prompts in the host, outside all site-provided markup. */
@Composable internal fun SiteAccountDialogs(model: CinemaModel) {
    val accounts = model.catalog.siteAccounts
    val pending by accounts.pending.collectAsState()
    val change = pending
    if (change != null) {
        key(change) { SiteChangeDialog(model,change) }
        return
    }
    val unified = model.unifiedAuth
    val site = unified?.site ?: model.managingSite ?: return
    val version by model.store.revision.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val repo = remember(site,generation) { model.catalog.repositoryFor(site) }
    val repoSites = remember(repo,site,generation) {
        (repo?.sites ?: listOf(site)).filter { SiteAccounts.eligible(it) }
    }
    val repoName = repo?.name?.ifBlank { site.name } ?: site.name
    val jar = remember(site,version,generation) { model.catalog.siteGrant(site) }
    if (model.store.flag("private") || site.fromPeer || !SiteAccounts.eligible(site)) {
        LaunchedEffect(site,unified) {
            model.dismissUnifiedAuth()
            unified?.onFallbackOriginal?.invoke() ?: model.alert("请在本机普通模式打开已启用的站点")
        }
        return
    }
    key(site,unified,jar) {
        var selected by remember(unified) { mutableStateOf(unified?.login) }
        var signingIn by remember { mutableStateOf<Consent?>(null) }
        var autoLoginTried by remember(unified) { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var failure by remember { mutableStateOf("") }
        var retry by remember { mutableStateOf<SpiderActionRequest?>(null) }
        var preferDirectReuse by remember { mutableStateOf(true) }
        val authScope = rememberCoroutineScope()
        val login = selected
        fun closeAll() {
            if (!saving) model.dismissUnifiedAuth()
        }
        fun dismiss() {
            if (!saving) {
                if (login != null && unified?.login == null) selected = null else closeAll()
            }
        }
        fun returnToOriginal(service: LoginSite? = login) {
            if (saving) return
            val fallback = unified?.onFallbackOriginal
            val target = service ?: unified?.login
            if (target != null) model.catalog.useOriginalSiteImpl(site,target,true)
            else LoginSite.entries.filter {
                accounts.repoStatus(site.source,repoSites,it) in setOf(SiteAccess.SHARED,SiteAccess.LINKED)
            }.forEach { model.catalog.useOriginalSiteImpl(site,it,true) }
            model.dismissUnifiedAuth()
            if (fallback != null) fallback()
            else model.alert("已切换为使用原仓库实现，请重新触发站点操作")
        }
        fun applied(retryAllowed: Boolean) {
            failure = ""
            val after = unified?.onAuthorized
            if (retryAllowed && after != null) {
                model.dismissUnifiedAuth()
                after()
                return
            }
            selected = null
            retry = model.spiderAction?.takeIf { retryAllowed && it.site === site && it.onAuthorized != null }
        }
        // When entering for a specific service and the app is not signed in yet,
        // automatically open the app's unified login page.
        LaunchedEffect(login,autoLoginTried) {
            if (login != null && !autoLoginTried && signingIn == null && accounts.label(login).isEmpty()) {
                autoLoginTried = true
                signingIn = synchronized(model.store) {
                    Consent(model.store.loginRevision(login),model.store.siteAccountRevision.value,"")
                }
            }
        }
        val signIn = signingIn
        if (login != null && signIn != null) {
            HostLogin(
                model = model,
                site = site,
                jar = jar.orEmpty(),
                login = login,
                snapshot = signIn,
                fallbackLabel = "返回原仓库实现",
                onFallback = { returnToOriginal(login) },
                close = {
                    signingIn = null
                    if (unified?.login != null && accounts.label(login).isEmpty()) closeAll()
                }
            ) {
                signingIn = null
                retry = null
                authScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            runCatching { model.catalog.ensureLocal(site) }
                            val freshLogin = synchronized(model.store) { model.store.loginRevision(login) }
                            val freshAccess = synchronized(model.store) { model.store.siteAccountRevision.value }
                            val targetRepo = model.catalog.repositoryFor(site) ?: repo
                                ?: Repository(site.source, repoName, org.json.JSONObject(), repoSites, emptyList())
                            model.catalog.grantRepositoryAccount(
                                targetRepo, login,
                                shared = !site.script && (preferDirectReuse || login == LoginSite.ALI),
                                expected = freshLogin, expectedAccess = freshAccess
                            )
                            model.store.flush(SiteAccounts.KEY)
                        }
                        model.alert("已登录并自动复用给当前仓库")
                        applied(true)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        model.alert("本机已登录，请确认授权复用给当前仓库")
                    }
                }
            }
        } else Form(if (login == null) "应用统一授权" else "${login.label} · 统一授权",::dismiss) {
            Text("仓库：${repoName.take(64)}",style=typography.titleMedium)
            Text("仓库级复用 · 当前仓库共 ${repoSites.size} 个兼容站点（非单站点）",
                style=typography.bodySmall,color=palette.onSurfaceVariant)
            if (unified?.reason?.isNotBlank() == true) {
                Text(unified.reason,style=typography.bodySmall,color=palette.primary)
            }
            if (login == null) {
                val blocked = retry
                if (blocked != null && model.spiderAction === blocked)
                    Action("重试原线路",Icons.Outlined.PlayCircle,primary=true,modifier=Modifier.fillMaxWidth()) {
                        if (model.spiderAction === blocked) {
                            model.dismissUnifiedAuth()
                            model.dismissSpiderAction()
                            blocked.onAuthorized?.invoke()
                        }
                    }
                if (jar != null) {
                    val filesFirst = remember(site,jar,version) { model.catalog.hostFilesFirst(site) }
                    Toggle("优先使用本站的播放方案",
                        if (!filesFirst) "先让站点处理网盘分享和磁力地址，沿用站点设置的线路、下载和代理。"
                        else "应用优先打开可识别的磁力地址和支持的公开分享。已授权仓库的账号仍按规则复用。", !filesFirst) {
                        if (!model.catalog.hostFilesFirst(site,jar,!it)) model.alert("站点或授权已变化，请重新打开统一授权")
                    }
                }
                Text("选择网盘或 B 站服务：已登录账号可直接授权复用给整个当前仓库；未登录将自动弹出应用统一登录页。",style=typography.bodyMedium)
                Panel {
                    LoginSite.entries.filter { !site.script || SiteAccounts.canDelegateScript(site,it) }.forEach { service ->
                        val state = accounts.repoStatus(site.source,repoSites,service)
                        val signed = accounts.label(service)
                        val original = accounts.isUsingOriginalImpl(site.source,service)
                        val label = when {
                            original -> "当前使用原仓库实现 · 点此切换统一授权"
                            state == SiteAccess.SHARED -> "当前仓库已授权复用 · " + signed.take(32)
                            state == SiteAccess.LINKED -> "当前仓库已开通代查 · " + signed.take(32)
                            state == SiteAccess.DETACHED -> "已撤销当前仓库授权"
                            state == SiteAccess.CHANGED -> "账号或仓库已变化 · 请重新确认"
                            signed.isEmpty() -> "应用未登录 · 点此打开统一登录页"
                            else -> "应用已登录（${signed.take(24)}）· 可复用给当前仓库"
                        }
                        Entry(service.label,label,if (service == LoginSite.BILI) Icons.Outlined.SmartDisplay else Icons.Outlined.Cloud) {
                            selected = service
                            autoLoginTried = false
                            failure = ""
                        }
                    }
                }
                if (unified?.onFallbackOriginal != null) {
                    Action("返回原仓库实现",Icons.Outlined.SettingsBackupRestore,modifier=Modifier.fillMaxWidth()) {
                        returnToOriginal(null)
                    }
                }
            } else {
                val snapshot = remember(login,version) { synchronized(model.store) {
                    Consent(model.store.loginRevision(login),model.store.siteAccountRevision.value,accounts.label(login))
                } }
                val owner = snapshot.owner
                val state = accounts.repoStatus(site.source,repoSites,login)
                val receive = owner.isEmpty()
                val revision by model.store.siteAccountRevision.collectAsState()
                val scope = rememberCoroutineScope()
                if (!saving && snapshot.access != revision) {
                    Text("账号或授权已变化，请返回重新核对。",color=palette.error)
                } else {
                    if (!receive) {
                        Text("应用已登录账号 · ${owner.take(48)}",style=typography.titleSmall,color=palette.primary)
                        Text("授权后，当前仓库「${repoName.take(40)}」内全部 ${repoSites.size} 个兼容站点将统一复用该${login.label}账号，无需逐站扫码登录。",
                            style=typography.bodyMedium)
                        if (!site.script && login != LoginSite.ALI) {
                            Toggle("向仓库组件直接复用凭据（推荐）",
                                if (preferDirectReuse) "向当前仓库内已启用兼容组件提供${login.label}凭据，网盘/B站全站可直接播放与搜索。"
                                else "仅由流光宿主代查官方接口，不向第三方组件提供原始 Cookie。",
                                preferDirectReuse) { preferDirectReuse = it }
                        } else if (login == LoginSite.ALI) {
                            Text("阿里云盘将向当前仓库兼容组件提供访问令牌，续期令牌保留在应用内。",style=typography.bodySmall)
                        }
                        Action("授权并复用给当前仓库（${repoSites.size} 个站点）",
                            Icons.Outlined.VerifiedUser,primary=true,enabled=!saving,modifier=Modifier.fillMaxWidth()) {
                            if (saving) return@Action
                            saving = true
                            failure = ""
                            scope.launch {
                                try {
                                    val targetRepo = repo ?: Repository(site.source,repoName,org.json.JSONObject(),repoSites,emptyList())
                                    withContext(Dispatchers.IO) {
                                        model.catalog.grantRepositoryAccount(targetRepo,login,
                                            shared = !site.script && (preferDirectReuse || login == LoginSite.ALI),
                                            expected = snapshot.login,expectedAccess = snapshot.access)
                                    }
                                    model.store.flush(SiteAccounts.KEY)
                                    model.alert("已将${login.label}账号授权复用给当前仓库")
                                    applied(true)
                                } catch (e: CancellationException) { throw e }
                                catch (e: UserProblem) { failure = e.forUser() }
                                catch (_: Exception) { failure = "授权失败，请检查账号状态后重试" }
                                finally { saving = false }
                            }
                        }
                    } else {
                        Text("应用内尚未登录${login.label}。点击下方按钮将打开应用统一登录页，登录完成后即可复用给当前仓库。",style=typography.bodyMedium)
                    }
                    Action(if (receive) "打开应用统一登录页（${login.label}）" else "切换或重新登录${login.label}",
                        if (login == LoginSite.BILI) Icons.Outlined.SmartDisplay else Icons.Outlined.Cloud,
                        primary=receive,enabled=!saving,modifier=Modifier.fillMaxWidth()) {
                        if (!saving) {
                            failure = ""
                            signingIn = snapshot
                        }
                    }
                    Action("返回原仓库实现",Icons.Outlined.SettingsBackupRestore,enabled=!saving,modifier=Modifier.fillMaxWidth()) {
                        returnToOriginal(login)
                    }
                    if (!receive && state in setOf(SiteAccess.LINKED,SiteAccess.SHARED)) {
                        var disconnect by remember(login) { mutableStateOf(false) }
                        TextButton({ disconnect = true },Modifier.focusRing(controlRadius),enabled=!saving) {
                            Text("撤销当前仓库的${login.label}授权")
                        }
                        if (disconnect) Confirm("撤销当前仓库授权？",
                            "停止向「${repoName.take(40)}」继续提供${login.label}账号复用，保留应用内登录和网盘数据。","撤销",{ disconnect = false }) {
                            disconnect = false
                            try {
                                val targetRepo = repo ?: Repository(site.source,repoName,org.json.JSONObject(),repoSites,emptyList())
                                model.catalog.detachRepositoryAccount(targetRepo,login,snapshot.access)
                                model.alert("已撤销当前仓库授权")
                                applied(false)
                            } catch (_: Exception) { failure = "授权已变化，请返回重试" }
                        }
                    }
                }
                if (failure.isNotEmpty()) Text(failure,color=palette.error)
                if (unified?.login == null) TextButton(::dismiss,Modifier.focusRing(controlRadius)) { Text("返回服务列表") }
            }
        }
    }
}

private class Consent(val login: Long, val access: Long, val owner: String)

/** Only first-party login surfaces can update the host account here. Neither
 * the component nor the repository supplies a URL, provider or callback. */
@Composable private fun HostLogin(model: CinemaModel, site: Site, jar: String, login: LoginSite,
                                  snapshot: Consent, fallbackLabel: String = "", onFallback: (() -> Unit)? = null,
                                  close: () -> Unit, done: () -> Unit) {
    val scope = rememberCoroutineScope()
    var website by remember { mutableStateOf<Account?>(null) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    fun current() = (model.managingSite === site || model.unifiedAuth?.site === site) &&
        (jar.isEmpty() || model.catalog.siteGrant(site) == jar) && !model.store.flag("private")
    fun cancel() {
        checking?.cancel()
        checking = null
        if (website == null) close() else { website = null; error = "" }
    }
    Dialog(onDismissRequest=::cancel,
        properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        Box(Modifier.fillMaxSize().background(palette.surface.copy(alpha=1f))) {
            val page = website
            if (page == null) {
                AuthorizationPage(model,login,::cancel,{ account ->
                    if (current() && account.type == login.provider && account.type.browser) website = account
                },fallbackLabel=fallbackLabel,onFallback=onFallback) { result ->
                    if (current() && (result is LoginStep.Drive || result is LoginStep.Bili)) done()
                    else close()
                }
            } else CloudLogin(page,error,checking != null,::cancel) { candidate ->
                if (checking == null && current() && candidate.type == login.provider && website === page) {
                    error = ""
                    checking = scope.launch {
                        try {
                            val checked = Servers.verify(candidate)
                            ensureActive()
                            LocalAuthorization.commit(model.store,login,LoginStep.Drive(checked),snapshot.login,beforeSave={
                                if (!current() || website !== page || model.store.siteAccountRevision.value != snapshot.access)
                                    throw UserProblem("账号或授权已变化，请返回重试")
                            })
                            model.catalog.accountChanged(login)
                            if (current() && website === page) done() else close()
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "登录未能确认，请核对本机账号和网络后重试" }
                        finally { if (isActive) checking = null }
                    }
                }
            }
        }
    }
}

@Composable private fun SiteChangeDialog(model: CinemaModel, change: SiteAccounts.Change) {
    val accounts = model.catalog.siteAccounts
    val binding = change.binding
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun decline() { accounts.dismiss(change) }
    val revision by model.store.siteAccountRevision.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    LaunchedEffect(change,revision,generation,busy) {
        if (!busy && (!accounts.current(change,android.os.SystemClock.elapsedRealtime()) ||
            model.catalog.siteGrant(binding.site) != binding.jar)) decline()
    }
    fun accept(global: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                accounts.confirm(change,global) { model.catalog.siteGrant(it) == binding.jar }
                model.catalog.accountChanged(binding.login)
                model.alert(if (change.clear) "已解除账号关联" else "已验证并保存登录")
                if (!change.clear) {
                    val pending = model.spiderAction
                    if (pending?.site === binding.site && pending.onAuthorized != null) {
                        model.dismissSpiderAction()
                        pending.onAuthorized.invoke()
                    }
                }
                decline()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "未能确认同一账号的有效登录，请在账号管理中核对" }
            finally { busy = false }
        }
    }
    LaunchedEffect(change) {
        delay((change.expires-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1))
        decline()
    }
    val label = binding.login.label
    Form(if (change.clear) "站点请求退出" else "站点请求保存登录",::decline) {
        Text("「${binding.site.name.take(64)}」 · $label")
        Text(if (change.clear) "只断开当前仓库，保留本机账号与其他仓库的关联。"
            else "仅当你刚在这个站点完成登录时确认。流光影院会向官方服务核验身份，保存或更新本机登录并关联本站。其他已获授权的组件也可按原权限使用更新后的登录。")
        if (error.isNotBlank()) Text(error,color=palette.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            Action(if (change.clear) "仅断开当前仓库" else "验证并保存",Icons.Outlined.VerifiedUser,primary=true,
                modifier=Modifier.fillMaxWidth()) { accept(false) }
        }
        TextButton(::decline,Modifier.focusRing(controlRadius)) { Text("取消") }
    }
}
