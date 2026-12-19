package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
        var failure by remember { mutableStateOf("") }
        val login = selected
        fun dismiss() { if (login != null) selected = null else model.managingSite = null }
        Form(if (login == null) "本站账号" else login.label,::dismiss) {
            Text(site.name.take(80),style=typography.titleMedium)
            if (login == null) {
                Text("选择要关联的账号。权限仅对本机这个站点和当前组件版本生效，换账号后需重新确认。",style=typography.bodyMedium)
                Panel {
                    LoginSite.entries.filter { it != LoginSite.ALI }.forEach { service ->
                        val state = accounts.status(site,service)
                        val label = when (state) {
                            SiteAccess.NATIVE -> "未关联 · 使用站点原有登录"
                            SiteAccess.RECEIVE -> "等待站点登录"
                            SiteAccess.LINKED -> "已关联 · " + accounts.label(service).take(32)
                            SiteAccess.DETACHED -> "已断开本站"
                            SiteAccess.CHANGED -> "账号已变化 · 请重新确认"
                        }
                        Entry(service.label,label,if (service == LoginSite.BILI) Icons.Outlined.SmartDisplay else Icons.Outlined.Cloud) {
                            selected = service
                            failure = ""
                        }
                    }
                }
                Text("阿里云盘使用独立令牌，请在云盘页管理。站点自有的设置和扫码入口仍可使用。",style=typography.bodySmall)
            } else {
                val snapshot = remember(login) { model.store.loginRevision(login) to accounts.label(login) }
                val owner = snapshot.second
                val state = accounts.status(site,login)
                val receive = owner.isEmpty()
                fun applyAccess(next: SiteAccess) {
                    try {
                        if (model.catalog.siteGrant(site) != jar) throw UserProblem("组件已变化")
                        accounts.configure(site,login,next,snapshot.first,jar)
                        model.catalog.accountChanged(login)
                        failure = ""
                        selected = null
                    } catch (_: Exception) { failure = "账号或站点已变化，请返回重试" }
                }
                Text(if (receive) "本机尚未登录。允许后，兼容站点可提交登录结果。你确认并通过官方校验后才保存。"
                    else "使用本机账号「${owner.take(48)}」。流光影院代查登录和会员状态，并在你点播时向站点提供对应播放地址。")
                Text("不向站点提供本机 Cookie 明文，不授权删除、转存或读取其他文件。站点更新或清除登录时会再次询问。只关联你信任的组件。",style=typography.bodyMedium)
                if (state != SiteAccess.LINKED && state != SiteAccess.RECEIVE)
                    Action(if (receive) "允许提交登录" else "同意关联",Icons.Outlined.VerifiedUser,
                        primary=true,modifier=Modifier.fillMaxWidth()) {
                        applyAccess(if (receive) SiteAccess.RECEIVE else SiteAccess.LINKED)
                    }
                if (state != SiteAccess.DETACHED)
                    Action("仅断开本站",Icons.Outlined.LinkOff,modifier=Modifier.fillMaxWidth()) { applyAccess(SiteAccess.DETACHED) }
                if (state != SiteAccess.NATIVE)
                    TextButton({ applyAccess(SiteAccess.NATIVE) }) { Text("恢复默认处理") }
                if (failure.isNotEmpty()) Text(failure,color=palette.error)
                TextButton(::dismiss) { Text("返回账号列表") }
            }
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
            else "仅当你刚在这个站点完成登录时确认。流光影院将向官方服务核验身份，并把登录保存到本机账号管理。")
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
