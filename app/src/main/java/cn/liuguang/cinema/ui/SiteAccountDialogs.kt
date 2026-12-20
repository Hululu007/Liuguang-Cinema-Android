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
import java.net.URI

/** Keep permission prompts in the host, outside all site-provided markup. */
@Composable internal fun SiteAccountDialogs(model: CinemaModel) {
    val accounts = model.catalog.siteAccounts
    val pending by accounts.pending.collectAsState()
    val change = pending
    if (change != null) {
        key(change) { SiteChangeDialog(model,change) }
        return
    }
    val site = model.managingSite ?: return
    val version by model.store.revision.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val jar = remember(site,version,generation) { model.catalog.siteGrant(site) }
    if (jar == null || model.store.flag("private")) {
        LaunchedEffect(site) { model.managingSite = null; model.alert("请在本机普通模式打开已启用的站点") }
        return
    }
    key(site,jar) {
        var selected by remember { mutableStateOf<LoginSite?>(null) }
        var signingIn by remember { mutableStateOf<Consent?>(null) }
        var saving by remember { mutableStateOf(false) }
        var failure by remember { mutableStateOf("") }
        var retry by remember { mutableStateOf<SpiderActionRequest?>(null) }
        val login = selected
        fun dismiss() {
            if (!saving) {
                if (login != null) selected = null else model.managingSite = null
            }
        }
        fun applied(retryAllowed: Boolean) {
            failure = ""
            selected = null
            retry = model.spiderAction?.takeIf { retryAllowed && it.site === site && it.onAuthorized != null }
        }
        val signIn = signingIn
        if (login != null && signIn != null) {
            // Remove the consent form while logging in. On return, capture a
            // fresh owner and revision; never carry selected components over.
            HostLogin(model,site,jar,login,signIn,{ signingIn = null }) {
                signingIn = null
                retry = null
                val active = accounts.status(site,login)
                if (active in setOf(SiteAccess.LINKED,SiteAccess.SHARED)) {
                    applied(true)
                    model.alert("本机已登录，已保留原有授权")
                } else model.alert("本机已登录。请核对本站授权方式")
            }
        } else Form(if (login == null) "本站账号" else login.label,::dismiss) {
            Text(site.name.take(80),style=typography.titleMedium)
            if (login == null) {
                val blocked = retry
                if (blocked != null && model.spiderAction === blocked)
                    Action("重试原线路",Icons.Outlined.PlayCircle,primary=true,modifier=Modifier.fillMaxWidth()) {
                        if (model.spiderAction === blocked && model.catalog.siteGrant(site) == jar) {
                            model.managingSite = null
                            model.dismissSpiderAction()
                            blocked.onAuthorized?.invoke()
                        }
                    }
                val filesFirst = remember(site,jar,version) { model.catalog.hostFilesFirst(site) }
                Toggle("优先使用本站的播放方案",
                    if (!filesFirst) "先让本站处理网盘分享和磁力地址，沿用本站设置的线路、下载和代理。"
                    else "应用优先打开可识别的磁力地址和支持的公开分享。已关联账号的线路仍按授权处理。", !filesFirst) {
                    if (!model.catalog.hostFilesFirst(site,jar,!it)) model.alert("站点或授权已变化，请重新打开本站账号")
                }
                Text("请选择服务。授权只对已选站点的当前组件和账号生效。新站点、其他账号和更新后的组件都要另行确认。",style=typography.bodyMedium)
                Panel {
                    LoginSite.entries.filter { !site.script || SiteAccounts.canDelegateScript(site,it) }.forEach { service ->
                        val state = accounts.status(site,service)
                        val label = when (state) {
                            SiteAccess.NATIVE -> if (accounts.label(service).isEmpty()) "本机未登录 · 使用站点原有登录"
                                else "本机已登录 · 本站尚未关联"
                            SiteAccess.RECEIVE -> "等待站点登录"
                            SiteAccess.LINKED -> "宿主代查 · " + accounts.label(service).take(32)
                            SiteAccess.SHARED -> "组件已授权复用 · " + accounts.label(service).take(32)
                            SiteAccess.DETACHED -> "已断开本站"
                            SiteAccess.CHANGED -> "账号或组件已变化 · 请重新确认"
                        }
                        Entry(service.label,label,if (service == LoginSite.BILI) Icons.Outlined.SmartDisplay else Icons.Outlined.Cloud) {
                            selected = service
                            failure = ""
                        }
                    }
                }
                Text(if (site.script) "脚本可申请官方只读代查，无法取得本机凭据。站点自有的设置和扫码仍可使用。"
                    else "站点自有的设置和扫码仍可使用。组件已获授权表示允许取用凭据，登录状态和播放结果请到原站核对。",style=typography.bodySmall)
            } else {
                val snapshot = remember(login) { synchronized(model.store) {
                    Consent(model.store.loginRevision(login),model.store.siteAccountRevision.value,accounts.label(login))
                } }
                val owner = snapshot.owner
                val state = accounts.status(site,login)
                val receive = owner.isEmpty()
                val revision by model.store.siteAccountRevision.collectAsState()
                if (!saving && snapshot.access != revision) {
                    Text("账号或授权已变化，请返回重新核对。",color=palette.error)
                } else {
                    fun applyAccess(next: SiteAccess) {
                        if (!saving) try {
                            synchronized(model.store) {
                                if (model.catalog.siteGrant(site) != jar || snapshot.access != model.store.siteAccountRevision.value)
                                    throw UserProblem("组件已变化")
                                accounts.configure(site,login,next,snapshot.login,jar)
                            }
                            model.catalog.accountChanged(login)
                            applied(next == SiteAccess.LINKED)
                        } catch (_: Exception) { failure = "账号或站点已变化，请返回重试" }
                    }
                    if (!receive) Text("本机账号 · ${owner.take(48)}")
                    Text(if (receive) "可先登录流光影院，再单独选择本站权限。"
                        else "重新登录会更新本机账号。同一账号保留已有授权，换账号后请重新核对。",style=typography.bodySmall)
                    Action(if (receive) "使用内置${login.label}登录" else "重新登录${login.label}",
                        if (login == LoginSite.BILI) Icons.Outlined.SmartDisplay else Icons.Outlined.Cloud,
                        primary=receive,enabled=!saving,modifier=Modifier.fillMaxWidth()) {
                        if (!saving && snapshot.access == model.store.siteAccountRevision.value && model.catalog.siteGrant(site) == jar) {
                            failure = ""
                            signingIn = snapshot
                        }
                    }
                    if (site.script) {
                        if (receive) Text("登录后可为本站开通只读代查。脚本不能提交或保存本机账号。")
                        else ScriptConsent(model,site,jar,login,snapshot,state,
                            done = { applied(true) },failed = { failure = it })
                    } else if (login == LoginSite.ALI) {
                        Text(if (receive) "登录后，可向选定组件授权访问令牌。"
                            else "只向支持访问令牌的组件提供当前访问令牌。续期令牌留在本机，要求独立扫码或续期令牌的组件仍需使用原站授权。")
                    } else {
                        Text(if (receive) "本机尚未登录。允许后，兼容站点可提交登录结果。你确认并通过官方校验后才保存。"
                            else if (login == LoginSite.BILI) "代查可返回登录、会员信息、你发起的公开搜索结果和当前分集播放信息。仅在 B 站官方接口复用本机验证，组件拿不到登录 Cookie、收藏夹或历史。"
                            else "代查仅向兼容组件提供登录、会员信息和当前分集的播放结果。组件拿不到本机 Cookie，也不能通过代查删除或转存文件。",style=typography.bodyMedium)
                        val expandSearch = state == SiteAccess.LINKED && login == LoginSite.BILI && !accounts.allowsPublicSearch(site)
                        if (expandSearch || state != SiteAccess.LINKED && state != SiteAccess.RECEIVE)
                            Action(if (receive) "允许提交登录" else if (expandSearch) "允许代查本站的公开搜索"
                                else if (state == SiteAccess.SHARED) "本站改为仅代查" else "同意代查",
                                Icons.Outlined.VerifiedUser,primary=true,modifier=Modifier.fillMaxWidth()) {
                                applyAccess(if (receive) SiteAccess.RECEIVE else SiteAccess.LINKED)
                            }
                    }
                    if (!receive && SiteAccounts.canShare(site)) {
                        key(login,generation) {
                            ComponentConsent(model,site,jar,login,snapshot,saving,{ saving = it },
                                done = { applied(true) },failed = { failure = it })
                        }
                    }
                    if (state != SiteAccess.DETACHED && (!site.script || state != SiteAccess.NATIVE))
                        Action("仅断开本站",Icons.Outlined.LinkOff,modifier=Modifier.fillMaxWidth()) { applyAccess(SiteAccess.DETACHED) }
                    val batch = accounts.batchSize(site,login)
                    if (batch > 1) {
                        var disconnect by remember(login) { mutableStateOf(false) }
                        TextButton({ disconnect = true },enabled=!saving) { Text("撤销本批授权（$batch 个站点）") }
                        if (disconnect) Confirm("撤销本批授权？","同时断开这次授权的 $batch 个站点，保留本机账号和网盘数据。已被组件保存的副本无法收回。","撤销",{ disconnect = false }) {
                            try {
                                accounts.detachBatch(site,login,snapshot.access)
                                model.catalog.accountChanged(login)
                                applied(false)
                            } catch (_: Exception) { failure = "授权已变化，请返回重试" }
                            disconnect = false
                        }
                    }
                    if (state != SiteAccess.NATIVE)
                        TextButton({ applyAccess(SiteAccess.NATIVE) }) { Text("恢复默认处理") }
                }
                if (failure.isNotEmpty()) Text(failure,color=palette.error)
                TextButton(::dismiss) { Text("返回账号列表") }
            }
        }
    }
}

private class Consent(val login: Long, val access: Long, val owner: String)
private class ApprovedComponent(val name: String, val selection: SiteAccounts.Selection)

@Composable private fun ScriptConsent(model: CinemaModel, site: Site, jar: String, login: LoginSite,
                                       snapshot: Consent, state: SiteAccess, done: () -> Unit, failed: (String) -> Unit) {
    val accounts = model.catalog.siteAccounts
    val bili = login == LoginSite.BILI
    val searchAllowed = bili && accounts.allowsPublicSearch(site)
    val playbackAllowed = bili && accounts.biliConsent(site) != null
    var search by remember(snapshot) { mutableStateOf(searchAllowed) }
    var playback by remember(snapshot) { mutableStateOf(playbackAllowed) }
    var confirm by remember(snapshot) { mutableStateOf(false) }
    val kind = site.scriptSource?.typeName.orEmpty()
    Text("$kind · SHA-256 ${jar.take(12)}…",style=typography.bodySmall)
    Text("允许本站脚本查询是否已登录。流光影院只向对应官方接口查询，不提供账号凭据、身份资料、会员等级、私人文件、收藏或历史。")
    if (bili) {
        Toggle("允许代查本站的公开搜索","仅限你主动提交的关键词和当前页，公开搜索结果会返回本站脚本。",search) { search = it }
        Toggle("允许用本机账号播放 B 站官方视频","仅当你选择官方视频时由流光影院播放。关闭时使用游客权限。",playback) { playback = it }
    }
    if (state != SiteAccess.LINKED || search != searchAllowed || playback != playbackAllowed)
        Action(if (state == SiteAccess.LINKED) "更新代查权限" else "同意仅为本站代查",
            Icons.Outlined.VerifiedUser,primary=true,modifier=Modifier.fillMaxWidth()) { confirm = true }
    if (confirm) {
        val scopes = buildList {
            add("登录状态")
            if (search) add("主动公开搜索")
            if (playback) add("应用内官方视频播放")
        }.joinToString("、")
        Confirm("确认本站权限？","仅为「${site.name.take(48)}」使用「${snapshot.owner.take(32)}」的${login.label}账号。允许$scopes" +
            "。脚本无法取得登录凭据，其他站点需另行确认。","确认",{ confirm = false }) {
            confirm = false
            try {
                synchronized(model.store) {
                    if (model.catalog.siteGrant(site) != jar) throw UserProblem("脚本已变化")
                    accounts.configureScript(site,login,snapshot.login,snapshot.access,jar,search,playback)
                }
                model.catalog.accountChanged(login)
                done()
            } catch (_: Exception) { failed("账号或脚本已变化，请返回重试") }
        }
    }
}

/** Only first-party login surfaces can update the host account here. Neither
 * the component nor the repository supplies a URL, provider or callback. */
@Composable private fun HostLogin(model: CinemaModel, site: Site, jar: String, login: LoginSite,
                                  snapshot: Consent, close: () -> Unit, done: () -> Unit) {
    val scope = rememberCoroutineScope()
    var website by remember { mutableStateOf<Account?>(null) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    fun current() = model.managingSite === site && model.catalog.siteGrant(site) == jar && !model.store.flag("private")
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
                }) { result ->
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

/** Expanding the scope never selects another repository by default. Show a
 * source and binary digest even when two repositories use the same name. */
@Composable private fun ComponentConsent(model: CinemaModel, site: Site, jar: String, login: LoginSite,
                                         snapshot: Consent, saving: Boolean, setSaving: (Boolean) -> Unit,
                                         done: () -> Unit, failed: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var all by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var others by remember { mutableStateOf(setOf<ApprovedComponent>()) }
    var confirm by remember { mutableStateOf(false) }
    val groups by produceState<List<ApprovedComponent>?>(null) {
        value = withContext(Dispatchers.IO) {
            model.catalog.entries.value.flatMap { repository ->
                val host = runCatching { URI(repository.origin).host }.getOrNull().orEmpty()
                val label = listOf(repository.name.take(40),host.take(64)).filter(String::isNotBlank).joinToString(" · ")
                repository.sites.mapNotNull { candidate ->
                    if (SiteAccounts.canShare(candidate)) model.catalog.siteGrant(candidate)?.let { it to candidate } else null
                }.groupBy({ it.first },{ it.second }).map { (digest,sites) ->
                    ApprovedComponent(label.ifBlank { sites.first().name.take(40) },SiteAccounts.Selection(sites,digest))
                }
            }
        }
    }
    val available = groups.orEmpty()
    val own = available.firstOrNull { group -> group.selection.sites.any { it === site } }
    val credential = if (login == LoginSite.ALI) "访问令牌" else "Cookie"
    Text("组件直接复用",style=typography.titleMedium)
    Text("第三方组件会拿到真实$credential，可能读取、修改或转存账号内的数据。请只选可信来源。撤销会停止继续提供凭据，无法收回已交给组件的副本。",color=palette.error,style=typography.bodySmall)
    if (groups == null) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    if (own == null) { Text("组件已变化，请重新打开本站。"); return }
    Text("${own.name} · SHA-256 ${jar.take(12)}…",style=typography.bodySmall)
    if (own.selection.sites.size > 1) Toggle("同仓共用组件的所有站点",
        "共 ${own.selection.sites.size} 个已启用站点，关闭时仅授权本站",all) { all = it }
    if (available.size > 1) {
        TextButton({ expanded = !expanded }) { Text(if (expanded) "收起其他组件" else "另选仓库或组件（已选 ${others.size}）") }
        if (expanded) {
            available.filter { it !== own }.forEach { component ->
                val selected = component.selection
                Toggle(component.name,"${selected.sites.size} 个站点 · SHA-256 ${selected.jar.take(12)}…",
                    component in others) { others = if (it) others + component else others - component }
            }
        }
    }
    val targets = listOf(if (all) own.selection else SiteAccounts.Selection(listOf(site),jar)) + others.map { it.selection }
    val count = targets.sumOf { it.sites.size }
    val repositories = targets.map { it.sites.first().source }.distinct().size
    Action("授权复用 · $repositories 个仓库，$count 个站点",Icons.Outlined.VerifiedUser,
        enabled=!saving,modifier=Modifier.fillMaxWidth()) { confirm = true }
    if (confirm) Confirm("授权第三方组件？",
        "将「${snapshot.owner.take(32)}」的${login.label}$credential 提供给 $repositories 个仓库中的 ${targets.size} 个组件、$count 个站点。已交出的凭据可能被保存或转发。",
        "授权",{ confirm = false }) {
        confirm = false
        setSaving(true)
        scope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) { model.catalog.grantSelectedAccounts(targets,login,snapshot.login,snapshot.access) }
                model.store.flush(SiteAccounts.KEY)
                done()
            } catch (e: CancellationException) { throw e }
            catch (e: UserProblem) { failed(e.forUser()) }
            catch (_: Exception) { failed("无法完成授权，请检查本机账号和存储状态") }
            finally { setSaving(false) }
        }
    }
}

@Composable private fun SiteChangeDialog(model: CinemaModel, change: SiteAccounts.Change) {
    val accounts = model.catalog.siteAccounts
    val binding = change.binding
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var all by remember { mutableStateOf(false) }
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
    if (all) {
        Confirm("退出这一个账号？","会从本机移除当前${label}登录，所有关联站点都将失去该账号。其他账号和网盘文件不受影响。","退出账号",{ all = false }) {
            all = false
            accept(true)
        }
    } else Form(if (change.clear) "站点请求退出" else "站点请求保存登录",::decline) {
        Text("「${binding.site.name.take(64)}」 · $label")
        Text(if (change.clear) "可以只断开本站，保留本机账号与其他站点的关联。"
            else "仅当你刚在这个站点完成登录时确认。流光影院会向官方服务核验身份，保存或更新本机登录并关联本站。其他已获授权的组件也可按原权限使用更新后的登录。")
        if (error.isNotBlank()) Text(error,color=palette.error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            Action(if (change.clear) "仅断开本站" else "验证并保存",Icons.Outlined.VerifiedUser,primary=true,
                modifier=Modifier.fillMaxWidth()) { accept(false) }
            if (change.clear) TextButton({ all = true }) { Text("从本机退出当前账号") }
        }
        TextButton(::decline) { Text("取消") }
    }
}
