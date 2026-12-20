package cn.liuguang.cinema.ui

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import cn.liuguang.cinema.BiliVerificationRequest
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.forUser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** The login remains in the vault. Only cookies applicable to the official API
 * leave this surface, never the captcha vendor's origin or a third-party page. */
@Composable
internal fun BiliVerificationSheet(model: CinemaModel, request: BiliVerificationRequest) {
    val accounts by model.store.siteAccountRevision.collectAsState()
    val catalog by model.catalog.generation.collectAsState()
    val valid = accounts == request.revision && catalog == request.generation && model.verificationCurrent(request)
    if (!valid) {
        LaunchedEffect(Unit) {
            model.dismissBiliVerification(request)
            model.alert("原操作或账号已变化，请重新发起验证")
        }
        return
    }
    LaunchedEffect(request) {
        val changes = request.changes ?: return@LaunchedEffect
        changes.first { !model.verificationCurrent(request) }
        if (model.biliVerification === request) {
            model.dismissBiliVerification(request)
            model.alert("联动请求已失效，请在电脑重新发起")
        }
    }
    val browser = remember(request) { VerificationBrowser(request.url,::biliTop,::biliFrame) }
    key(request) { VerificationDialog("B 站官方验证",browser,"https://api.bilibili.com/",
        dismiss={ model.dismissBiliVerification(request) },
        verify={ cookie,agent,current -> model.completeBiliVerification(request,cookie,agent,current) },
        resume={
            if (model.verificationCurrent(request)) {
                model.dismissBiliVerification(request)
                request.onVerified()
            }
        }) }
}

@Composable
internal fun VerificationDialog(title: String, browser: VerificationBrowser, cookieTarget: String,
                                dismiss: () -> Unit, verify: suspend (String,String,() -> Boolean) -> Boolean,
                                resume: () -> Unit) {
    val scope = rememberCoroutineScope()
    var check by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf(false) }
    var lastAuto by remember { mutableStateOf("") }
    val revision = browser.revision
    val ready = browser.ready
    val checking = check != null
    fun cancel() {
        check?.cancel()
        check = null
    }
    fun close() { finished = true; cancel(); dismiss() }
    fun reload(switch: Boolean = false) {
        cancel()
        status = ""
        lastAuto = ""
        browser.refresh(switch)
    }
    fun submit(manual: Boolean) {
        if (check != null || finished || !browser.ready || browser.revision != revision) return
        val cookie = browser.cookies(cookieTarget)
        if (cookie.isBlank()) {
            if (manual) status = "尚未收到验证信息。请完成网页上的步骤，或切换页面模式重试。"
            return
        }
        if (!manual) {
            if (cookie == lastAuto) return
            lastAuto = cookie
        }
        status = if (manual) "正在向原服务核对…" else ""
        val task = scope.launch(start=CoroutineStart.LAZY) {
            val own = currentCoroutineContext().job
            fun current() = own.isActive && !finished && browser.revision == revision && check === own
            try {
                val result = withTimeoutOrNull(16_000) { verify(cookie,browser.userAgent,::current) }
                ensureActive()
                if (!current()) return@launch
                when {
                    result == true -> { finished = true; resume() }
                    result == null -> status = "验证超时，原页面已保留。请检查网络后重试。"
                    manual -> status = "服务尚未确认，请完成网页上的验证后重试。也可以取消并返回原页面。"
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { if (current() && manual) status = e.forUser() }
            finally { if (check === own) check = null }
        }
        check = task
        task.start()
    }

    LaunchedEffect(ready,browser.settled,revision) {
        if (!ready) return@LaunchedEffect
        // A slider or an image challenge can complete without navigation.
        // Never poll the provider with the same cookie repeatedly.
        repeat(5) {
            delay(if (it==0) 1_400L else 3_000L)
            if (!finished) submit(false)
        }
    }
    LaunchedEffect(revision) { if (browser.revision == revision) cancel() }
    DisposableEffect(Unit) { onDispose { cancel() } }

    Dialog(onDismissRequest=::close,properties=DialogProperties(usePlatformDefaultWidth=false,
        dismissOnClickOutside=false,securePolicy=SecureFlagPolicy.SecureOn)) {
        val layout = LocalLayout.current
        val compact = layout.height < 430.dp
        Surface(Modifier.padding(if (compact) 4.dp else 10.dp).widthIn(max=840.dp).fillMaxWidth()
            .heightIn(max=850.dp).fillMaxHeight(),shape=largeRadius,color=palette.surface) {
            Column(Modifier.imePadding().padding(horizontal=12.dp,vertical=6.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title,style=typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(browser.origin.ifBlank { "正在打开官方网站…" },style=typography.labelMedium,
                            maxLines=1,overflow=TextOverflow.Ellipsis,color=palette.onSurfaceVariant)
                    }
                    TextButton({ reload(true) }) { Text(if (browser.desktop) "手机版" else "电脑版") }
                    Tool(Icons.Outlined.Refresh,"刷新页面") { reload() }
                }
                browser.Content(Modifier.weight(1f).fillMaxWidth())
                if (status.isNotBlank() || !compact) Text(
                    status.ifBlank { "请在网页上完成验证，通过后将继续原操作。" },
                    Modifier.padding(top=6.dp),style=typography.bodySmall,maxLines=if(compact) 1 else 3,
                    overflow=TextOverflow.Ellipsis,color=palette.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick=::close) { Text("取消") }
                    Button({ submit(true) },Modifier.weight(1f),enabled=ready && !checking && !finished) {
                        if (checking) CircularProgressIndicator(Modifier.size(17.dp),strokeWidth=2.dp)
                        Text("我已完成验证",maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

private val biliPages = setOf("bilibili.com","biliapi.net")
private val biliResources = biliPages + setOf("hdslb.com","bilivideo.com","bilivideo.cn","biliimg.com",
    "geetest.com","geevisit.com","geetest.network","gtimg.com","gtimg.cn","captcha.qq.com")
private fun String.belongsTo(domains: Set<String>): Boolean {
    val clean = lowercase().trimEnd('.')
    return clean.isNotBlank() && clean.none { it <= ' ' || it in "\\/@:%" } &&
        domains.any { clean == it || clean.endsWith(".$it") }
}
internal fun isAllowedBiliVerifyHost(host: String) = host.belongsTo(biliResources)
internal fun secureVerificationUrl(uri: Uri): Boolean =
    uri.scheme == "https" && uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
        uri.encodedAuthority?.let { authority ->
            val host = uri.host ?: return@let false
            host.isNotBlank() && (authority.equals(host,true) || authority.equals("$host:443",true))
        } == true
internal fun biliTop(uri: Uri) = secureVerificationUrl(uri) && uri.host.orEmpty().belongsTo(biliPages)
internal fun biliFrame(uri: Uri) = secureVerificationUrl(uri) && isAllowedBiliVerifyHost(uri.host.orEmpty())
