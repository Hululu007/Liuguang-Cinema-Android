package cn.liuguang.cinema.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.AuthorizationService
import cn.liuguang.cinema.platform.AuthorizationPhase
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.SystemIntegration
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException

internal object CredentialsInput {
    fun normalize(site: LoginSite, raw: String): String {
        var value = raw.trim()
        if (site == LoginSite.BILI) {
            val match = Regex("""(?i)(?:^|;\s*)SESSDATA=([^;]+)""").find(value)
            if (match != null) value = match.groupValues[1].trim()
        } else {
            value = value.replace(Regex("""(?i)^Cookie\s*:\s*"""), "").trim()
            if (site == LoginSite.ALI) value = value.replace(Regex("""(?i)^Bearer\s+"""), "").trim()
        }
        return value
    }
    fun valid(site: LoginSite, raw: String): Boolean {
        val value = normalize(site, raw)
        if (value.length !in 1..4096 || value.any { it.isISOControl() || it == '\r' || it == '\n' }) return false
        if (site == LoginSite.ALI) return value.all { it.code in 33..126 }
        return value.count { it == '=' } <= 32 && value.all { it.code in 32..126 }
    }
}

@Composable private fun LoginGraphic(code: LoginCode?, site: LoginSite, waiting: Boolean) {
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null,code) {
        value = null
        if (code != null) value = withContext(Dispatchers.Default) {
            QrAlbum.bitmap(code)?.asImageBitmap()
        }
    }
    val layout = LocalLayout.current
    Box(Modifier.size(if (layout.tv) 276.dp else 208.dp).background(Color.White,RoundedCornerShape(19.dp)).padding(10.dp),
        contentAlignment=Alignment.Center) {
        val ready = bitmap
        when {
            ready != null -> Image(ready,"${site.label}登录二维码",Modifier.fillMaxSize(),
                filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
            waiting || code != null -> CircularProgressIndicator(Modifier.size(32.dp),color=Color(0xff343948))
            else -> Icon(Icons.Outlined.QrCode2,null,Modifier.size(88.dp),tint=Color(0xff666a79))
        }
    }
}

/** The caller receives a verified result once, while its page and this request are still current. */
@Composable internal fun AuthorizationPage(
    model: CinemaModel,
    site: LoginSite,
    exit: () -> Unit,
    website: (Account) -> Unit = {},
    active: Boolean = true,
    fallbackLabel: String = "",
    onFallback: (() -> Unit)? = null,
    complete: (LoginStep) -> Unit
) = key(site,active) {
    val context = LocalContext.current
    val layout = LocalLayout.current
    var label by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var submit by remember { mutableIntStateOf(0) }
    var generation by remember { mutableIntStateOf(0) }
    var pendingLogin by remember { mutableStateOf<PendingBiliLogin?>(null) }
    var pendingRevision by remember { mutableLongStateOf(-1L) }
    var code by remember { mutableStateOf<LoginCode?>(null) }
    var status by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf("") }
    var verifying by remember { mutableStateOf(false) }
    var inForeground by remember { mutableStateOf(false) }
    var returned by remember { mutableStateOf(false) }
    var connectedName by remember { mutableStateOf("") }
    var completed by remember { mutableStateOf(false) }
    var askedNotification by remember { mutableStateOf(false) }
    var returnSettings by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf("") }
    var pendingSave by remember { mutableStateOf<LoginCode?>(null) }
    var pendingOpenClient by remember { mutableStateOf(false) }
    val installedPkg = remember(site,context,inForeground) { site.installedClient(context) }
    val watch = remember(generation,manual) { AuthorizationService.Watch(context,site) }
    val session = remember(generation,manual) { LoginSession(site).apply {
        onAliPhase = { phase ->
            AuthorizationService.trace(context,"ali_${phase.name}")
            when (phase) {
                AliPhase.SCANNED, AliPhase.SCAN_PENDING -> watch.update(AuthorizationPhase.SCANNED)
                AliPhase.CONFIRMED, AliPhase.DECODE, AliPhase.SIGNED_IN, AliPhase.RENEW,
                AliPhase.RENEW_FALLBACK, AliPhase.ACCESS -> watch.update(AuthorizationPhase.EXCHANGING)
                else -> Unit
            }
        }
    } }
    val host = LocalActivity.current
    val client = remember(host,session) { host?.let(::ClientAuthorization) }
    val guide = rememberPermissionGuide(session)
    val temporary = remember(session) { QrAlbum.Temporary(context) }
    var notificationPending by remember { mutableStateOf(false) }
    var pendingClient by remember(session) { mutableStateOf<Pair<LoginCode,Boolean>?>(null) }
    var reissue by remember { mutableStateOf<Boolean?>(null) }
    var dispatched by remember(session) { mutableStateOf(false) }
    var albumDelivered by remember(session) { mutableStateOf(false) }
    suspend fun monitorHandoff(album: Boolean = false): Boolean =
        !model.store.flag("private") && watch.begin(when {
            album && albumDelivered -> AuthorizationPhase.REPEAT
            album -> AuthorizationPhase.ALBUM
            else -> AuthorizationPhase.WAITING
        },session.remaining())
    val resumed = remember(session) { Channel<Unit>(Channel.CONFLATED) }
    val canOpenDirectly = remember(code,installedPkg,inForeground) {
        code?.directAvailable(context) == true
    }
    val scope = rememberCoroutineScope()
    var requestStorage: (() -> Unit)? = null
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationPending = false
        if (!granted) hint = "未允许通知，切回应用即可查看授权结果"
    }
    fun requestClient(challenge: LoginCode, saveFirst: Boolean) {
        if (pendingClient != null || notificationPending || saving || verifying || challenge !== code || session.remaining() <= 0) return
        fun proceed() {
            if (challenge === code && !verifying && session.remaining() > 0)
                pendingClient = challenge to saveFirst
        }
        if (askedNotification || installedPkg == null || Build.VERSION.SDK_INT < 33 ||
            SystemIntegration.notificationPermissionGranted(context) || model.store.flag("private")) {
            proceed()
            return
        }
        guide.explain(PermissionUse.Login,skip = { askedNotification = true; proceed() }) {
            if (challenge === code && session.remaining() > 0 && !verifying) {
                askedNotification = true
                notificationPending = true
                proceed()
                runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    .onFailure { notificationPending = false; hint = "可在系统设置中开启授权结果通知" }
            }
        }
    }
    fun saveQr(target: LoginCode, launchAfter: Boolean = false) {
        if (saving || target !== code || session.remaining() <= 0 || verifying) return
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingSave = target
            pendingOpenClient = launchAfter
            val launch = requestStorage
            if (launch == null) { pendingSave = null; pendingOpenClient = false; issue = "请在系统设置中允许存储权限后再保存二维码" }
            else runCatching { launch() }.onFailure { pendingSave = null; pendingOpenClient = false; issue = "请在系统设置中允许存储权限后再保存二维码" }
            return
        }
        saveMessage = ""
        saving = true
        val attempt = generation
        scope.launch {
            try {
                if (launchAfter) temporary.prepare(target,site.clientName,reuse=true) else QrAlbum.save(context,target,site.clientName)
                if (attempt != generation || code !== target || session.remaining() <= 0) return@launch
                if (launchAfter && inForeground) monitorHandoff(album=true)
                if (attempt != generation || code !== target || session.remaining() <= 0 || verifying) {
                    watch.close()
                    return@launch
                }
                if (launchAfter && inForeground && site.openScannerOrClient(context)) {
                    dispatched = true
                    albumDelivered = true
                    returned = true
                    saveMessage = "请在${site.clientName}首页点「扫一扫」，从最近或 LiuguangCinema 相册选择 ${temporary.stamp} 的二维码。"
                } else {
                    if (launchAfter) watch.close()
                    saveMessage = if (launchAfter) "未能打开${site.clientName}，请手动打开扫一扫并选取 ${temporary.stamp} 的图片。"
                        else "已保存到相册，可用${site.clientName}扫一扫选图授权"
                }
                hint = ""
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                if (generation == attempt) issue = if (ex is SecurityException) "需要存储权限才能保存二维码到相册" else ex.forUser()
            } finally { if (generation == attempt) saving = false }
        }
    }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingSave
        val launchAfter = pendingOpenClient
        pendingSave = null; pendingOpenClient = false
        if (target != null && target === code) {
            if (!granted) issue = "未允许存储权限，无法保存二维码到相册"
            else if (launchAfter) pendingClient = target to true
            else saveQr(target)
        }
    }
    requestStorage = {
        guide.explain(PermissionUse.QrAlbum, cancel = { pendingSave = null; pendingOpenClient = false }) {
            if (pendingSave === code && code != null && !verifying && session.remaining() > 0) {
                runCatching { storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
                    .onFailure { pendingSave = null; pendingOpenClient = false; issue = "无法请求相册权限" }
            } else {
                pendingSave = null
                pendingOpenClient = false
            }
        }
    }
    val deliver by rememberUpdatedState(complete)
    LaunchedEffect(pendingClient,notificationPending,inForeground,verifying,code,active) {
        if (!active) return@LaunchedEffect
        val (target, saveFirst) = pendingClient ?: return@LaunchedEffect
        if (notificationPending || !inForeground) return@LaunchedEffect
        if (target !== code || session.remaining() <= 0 || verifying) {
            pendingClient = null
            return@LaunchedEffect
        }
        if (saveFirst) {
            pendingClient = null
            saveQr(target,launchAfter = true)
            return@LaunchedEffect
        }
        if (!target.directAvailable(context)) {
            pendingClient = null
            hint = "客户端未提供直接确认入口，请选择扫一扫或用另一台设备扫码。"
            return@LaunchedEffect
        }
        val monitored = monitorHandoff()
        pendingClient = null
        if (!inForeground || target !== code || session.remaining() <= 0 || verifying) {
            watch.close()
            return@LaunchedEffect
        }
        val delivery = target.authorize(context,client)
        if (delivery != Handoff.SENT) watch.close()
        hint = when (delivery) {
            Handoff.SENT -> {
                dispatched = true
                returned = true
                if (monitored && SystemIntegration.notificationPermissionGranted(context))
                    "请在${site.clientName}中确认。若未自动返回，可点授权完成通知。"
                else "请在${site.clientName}中确认。若未自动返回，请切回流光影院。"
            }
            Handoff.NO_APP -> "未找到已验证的${site.clientName}，请用另一台设备扫码。"
            Handoff.UNSUPPORTED -> "此版本的${site.clientName}不支持直达确认页，可选择「保存二维码并打开客户端」从相册扫码。"
        }
    }
    fun clear() {
        pendingLogin?.cancel()
        pendingLogin = null
        watch.close()
        generation++
        FocusIslandNotifier.cancelAuthCompleteIsland(context)
        reissue = null; pendingClient = null; pendingOpenClient = false; saving = false
        code = null; verifying = false; returned = false; connectedName = ""; completed = false
        issue = ""; hint = ""; status = ""; seconds = 0; submit = 0; token = ""; saveMessage = ""; pendingSave = null
    }
    fun startClient(saveFirst: Boolean) {
        if (saving || verifying || pendingClient != null || notificationPending || reissue != null) return
        val challenge = code
        if (challenge == null || renewChallenge(session.remaining(),dispatched,albumDelivered,saveFirst)) {
            clear()
            reissue = saveFirst
        } else requestClient(challenge,saveFirst)
    }
    LaunchedEffect(session,code,reissue,inForeground,active) {
        if (!active) return@LaunchedEffect
        val save = reissue ?: return@LaunchedEffect
        val fresh = code ?: return@LaunchedEffect
        if (!inForeground || verifying) return@LaunchedEffect
        reissue = null
        requestClient(fresh,save)
    }
    fun leave() { clear(); exit() }
    BackHandler(active) { if (manual && !verifying) { clear(); manual=false } else leave() }
    LifecycleResumeEffect(session) {
        inForeground = true
        FocusIslandNotifier.cancelAuthCompleteIsland(context)
        if (code != null) seconds = ((session.remaining() + 999) / 1000).toInt()
        if (returned) {
            watch.close()
            client?.resumed()
            returned = false
            // Wake the serial poller. Returning to the app alone is never a
            // successful login, and does not consume or replace an album QR.
            resumed.trySend(Unit)
            hint = if (connectedName.isNotBlank() && completed) "已连接 $connectedName"
                else if (albumDelivered && code != null && session.remaining() > 0)
                    "正在核对授权。需要再次扫码时，可继续使用当前二维码。"
                else "正在核对授权结果。如果上次未成功，再点授权将生成新的二维码。"
            if (connectedName.isNotBlank() && completed) runCatching {
                Toast.makeText(context.applicationContext, "已连接 $connectedName", Toast.LENGTH_SHORT).show()
            }
        }
        onPauseOrDispose { inForeground = false }
    }
    DisposableEffect(session) {
        onDispose {
            temporary.close()
            watch.close()
        }
    }
    pendingLogin?.let { candidate ->
        key(candidate) {
            val revision by model.store.siteAccountRevision.collectAsState()
            DisposableEffect(candidate) { onDispose { candidate.cancel() } }
            if (!active || revision != pendingRevision || model.store.flag("private")) {
                LaunchedEffect(candidate) { candidate.cancel() }
            } else {
                val browser = remember(candidate) {
                    VerificationBrowser("https://www.bilibili.com/",::biliTop,::biliFrame)
                }
                VerificationDialog("B 站登录验证",browser,"https://api.bilibili.com/",
                    dismiss=candidate::cancel,
                    verify={ raw,agent,current ->
                        candidate.review(model.store.biliDirectory,raw,agent) {
                            current() && pendingLogin === candidate && active && !model.store.flag("private") &&
                                pendingRevision == model.store.siteAccountRevision.value
                        }
                    },
                    resume=candidate::confirm)
            }
        }
    }
    LaunchedEffect(session,code) {
        if (code == null) return@LaunchedEffect
        while (isActive && session.remaining() > 0) {
            seconds = ((session.remaining()+999)/1000).toInt()
            delay(500)
        }
        seconds = 0
    }
    LaunchedEffect(session,submit,active) {
        if (!active) return@LaunchedEffect
        val current = generation
        val loginRevision = model.store.loginRevision(site)
        val accessRevision = model.store.siteAccountRevision.value
        fun checkPage() { if (generation != current) throw CancellationException() }
        suspend fun save(result: LoginStep) {
            checkPage()
            verifying = true; code = null; hint = ""; status = "正在验证账号"
            watch.update(AuthorizationPhase.VERIFYING)
            if (site == LoginSite.ALI) session.onAliPhase(AliPhase.VERIFY)
            val verified = if (result is LoginStep.Drive) {
                val fallbackName = result.account.name.ifBlank { site.label }
                val account = Servers.verify(result.account.copy(name=label.trim().ifBlank { fallbackName }))
                LoginStep.Drive(account)
            } else if (result is LoginStep.BiliChallenge) {
                val candidate = result.candidate
                try {
                    if (site != LoginSite.BILI || model.store.flag("private") ||
                        model.store.siteAccountRevision.value != accessRevision) throw UserProblem("账号或授权已变化，请重新登录")
                    pendingRevision = accessRevision
                    pendingLogin = candidate
                    status = "请在 B 站官方页面完成验证"
                    candidate.await().also {
                        if (pendingLogin !== candidate || model.store.siteAccountRevision.value != accessRevision ||
                            model.store.flag("private")) throw UserProblem("账号或授权已变化，请重新登录")
                    }
                } finally {
                    candidate.cancel()
                    if (pendingLogin === candidate) pendingLogin = null
                }
            } else result
            checkPage()
            val verifiedName = when (verified) {
                is LoginStep.Drive -> verified.account.name
                is LoginStep.Bili -> verified.profile.name
                else -> ""
            }
            if (site == LoginSite.ALI) session.onAliPhase(AliPhase.SAVE)
            watch.update(AuthorizationPhase.SAVING)
            val saved = LocalAuthorization.commit(model.store,site,verified,loginRevision,beforeSave={
                checkPage()
                if (result is LoginStep.BiliChallenge &&
                    (model.store.flag("private") || model.store.siteAccountRevision.value != accessRevision))
                    throw UserProblem("账号或授权已变化，请重新登录")
            })
            if (site == LoginSite.ALI) session.onAliPhase(AliPhase.SAVED)
            checkPage()
            model.catalog.accountChanged(site)
            connectedName = verifiedName
            completed = true
            AuthorizationService.trace(context,if (inForeground) "verified_visible" else "verified_background")
            if (!inForeground) {
                val delivered = watch.complete(allowIdle=!returned) {
                    FocusIslandNotifier.showAuthCompleteIsland(context,model.store,site.clientName)
                    if (!model.store.flag("private")) SystemIntegration.vibrateAuthComplete(context)
                }
                // A verified client can delegate to its own task. Keep the notification
                // until the host is visible, regardless of whether Android accepts this.
                if (returned && (delivered || model.store.flag("private"))) {
                    client?.confirmed()
                    if (!inForeground) SystemIntegration.returnToApp(context,host)
                }
            }
            deliver(saved)
            verifying = false
        }
        val job = model.viewModelScope.launch {
            try {
                if (manual) {
                    if (submit > 0) {
                        val credential = CredentialsInput.normalize(site, token)
                        if (!CredentialsInput.valid(site, credential)) {
                            status = ""; issue = "凭据格式不正确，请检查后重试"
                            return@launch
                        }
                        status = "正在验证凭据"
                        val result = if (site == LoginSite.BILI) {
                            try { LoginStep.Bili(BiliSessionCheck.verify(credential), credential) }
                            catch (_: BiliVerificationNeeded) { LoginStep.BiliChallenge(PendingBiliLogin(credential)) }
                        } else LoginStep.Drive(Account(requireNotNull(site.provider), site.label, secret = credential))
                        save(result)
                    }
                    return@launch
                }
                status = "正在生成二维码"
                val challenge = session.start()
                checkPage()
                seconds = ((session.remaining()+999)/1000).toInt()
                code = challenge
                if (site == LoginSite.ALI) AuthorizationService.trace(context,"ali_issued")
                status = "等待扫码"
                var failures = 0
                while (isActive) {
                    if (session.remaining() <= 0) codeExpired()
                    withTimeoutOrNull((if (returned) 650L else 1200L) + failures * 1000L) { resumed.receive() }
                    checkPage()
                    if (session.remaining() <= 0) codeExpired()
                    val result = try { session.poll() } catch (error: IOException) {
                        checkPage()
                        if (++failures > 3) throw error
                        status = "网络波动，正在重试"
                        watch.update(AuthorizationPhase.RETRYING)
                        continue
                    }
                    checkPage()
                    failures = 0
                    when (result) {
                        LoginStep.Waiting -> {
                            status = if (session.checkingAliConfirmation) "正在等待阿里云盘确认" else "等待扫码"
                            watch.update(AuthorizationPhase.WAITING)
                        }
                        LoginStep.Scanned -> {
                            hint = ""
                            status = "已扫码，请在客户端确认"
                            watch.update(AuthorizationPhase.SCANNED)
                        }
                        else -> { save(result); break }
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (generation == current) {
                    if (site == LoginSite.ALI) AuthorizationService.trace(context,when (error) {
                        is UserProblem -> "ali_error_response"
                        is IOException -> "ali_error_network"
                        is SecurityException -> "ali_error_security"
                        else -> "ali_error_processing"
                    })
                    reissue = null; code = null; hint = ""; status = ""; saveMessage = ""
                    issue = error.forUser()
                    if (!inForeground && dispatched && !completed) {
                        watch.complete {
                            FocusIslandNotifier.showAuthFailureIsland(context,model.store,site.clientName,error is LoginExpired)
                        }
                    }
                }
            } finally {
                temporary.close()
                watch.close()
                if (generation == current) verifying = false
            }
        }
        try { job.join() } finally { job.cancel() }
    }
    @Composable fun ticket(modifier: Modifier) {
        Column(modifier.background(palette.surface.copy(alpha=1f),largeRadius).padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally,
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            val active = code?.takeIf { seconds > 0 }
            key(active) { LoginGraphic(active,site,issue.isEmpty() && status.isNotBlank() && code == null) }
            val expired = code != null && active == null
            Text(if (expired) "二维码已过期" else issue.ifBlank { status },
                Modifier.semantics { liveRegion=LiveRegionMode.Polite },textAlign=TextAlign.Center,
                style=typography.titleMedium, color=if (issue.isEmpty()) palette.onSurface else palette.error)
            if (!verifying) Row(verticalAlignment=Alignment.CenterVertically) {
                if (active != null) Text("${seconds / 60}:${(seconds % 60).toString().padStart(2,'0')}",
                    style=typography.labelLarge,color=palette.onSurfaceVariant)
                TextButton({ clear() },enabled=code != null || issue.isNotBlank()) {
                    Icon(Icons.Outlined.Refresh,null,Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp)); Text("刷新二维码")
                }
                if (active != null) TextButton({ saveQr(active) }, enabled = !saving) {
                    Icon(Icons.Outlined.SaveAlt,null,Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp)); Text(if (saving) "正在保存" else "保存二维码到相册")
                }
            }
            if (saveMessage.isNotBlank()) Text(saveMessage, style=typography.bodySmall, color=palette.secondary)
        }
    }
    @Composable fun actions(modifier: Modifier) {
        Column(modifier,verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if (manual) {
                val labelText = when (site) {
                    LoginSite.ALI -> "Open API Access Token"
                    LoginSite.QUARK -> "夸克 Cookie"
                    LoginSite.UC -> "UC Cookie"
                    LoginSite.BAIDU -> "百度 Cookie"
                    LoginSite.BILI -> "B 站 SESSDATA"
                }
                Text(when (site) {
                    LoginSite.ALI -> "使用阿里云盘开放平台的访问令牌，过期后需要重新填写。"
                    LoginSite.BILI -> "粘贴浏览器或官方客户端中的 SESSDATA（也可粘贴整段 Cookie）。"
                    else -> "粘贴登录 ${site.clientName} 后的 Cookie，仅在本机加密保存。"
                },style=typography.bodyMedium)
                Field(labelText,token,secret=true,paste=true,limit=4096) { token=it.trim(); issue="" }
                if (issue.isNotEmpty()) Text(issue,color=palette.error)
                Action(if (verifying) "正在验证" else "验证并保存",Icons.Outlined.CheckCircle,true,
                    token.isNotBlank() && !verifying,Modifier.fillMaxWidth()) { issue=""; saveMessage=""; submit++ }
                if (site == LoginSite.ALI) TextButton({ launchBrowser(context,model,"https://www.alipan.com/developer") }) { Text("前往开放平台") }
                if (site == LoginSite.BILI) TextButton({ launchBrowser(context,model,"https://www.bilibili.com/") }) { Text("前往哔哩哔哩") }
            } else {
                val scannerOnly = installedPkg != null && !canOpenDirectly
                val repeatScan = scannerOnly && albumDelivered && code != null && seconds > 0
                val canRequest = !verifying && (code != null || issue.isNotBlank()) && !saving &&
                    pendingClient == null && !notificationPending && reissue == null
                Text(when {
                    installedPkg == null -> "用另一台设备打开${site.clientName}扫一扫，扫描上方二维码。"
                    scannerOnly -> "在${site.clientName}首页点「扫一扫」，从相册选当前二维码。若要求再扫一次，请返回此页核对。"
                    else -> "请在${site.clientName}确认。若授权页仍停留，点按完成通知即可返回，无需再次确认。"
                },style=typography.bodyMedium)
                fun scan() {
                    guide.explain(PermissionUse.Scanner) { startClient(saveFirst = true) }
                }
                val label = when {
                    repeatScan -> "继续用当前二维码扫码"
                    scannerOnly -> "保存二维码并打开${site.clientName}首页"
                    else -> "用${site.clientName}授权"
                }
                Action(label,Icons.AutoMirrored.Outlined.OpenInNew,true,
                    canRequest,Modifier.fillMaxWidth()) {
                    when {
                        site.installedClient(context) == null -> hint = "未找到已验证的客户端，请用另一台设备扫码。"
                        canOpenDirectly -> startClient(saveFirst = false)
                        else -> scan()
                    }
                }
                if (installedPkg != null && canOpenDirectly && !verifying) {
                    Action("保存二维码并打开${site.clientName}", Icons.Outlined.QrCodeScanner, false,
                        canRequest,Modifier.fillMaxWidth()) { scan() }
                }
                if (hint.isNotEmpty()) Text(hint,style=typography.bodySmall,color=palette.onSurfaceVariant,
                    modifier=Modifier.semantics { liveRegion=LiveRegionMode.Polite })
                if (installedPkg != null && !model.store.flag("private")) {
                    TextButton({ returnSettings = !returnSettings }) {
                        Text(if (returnSettings) "收起返回设置" else "授权后未自动返回或没看到提醒？")
                    }
                    if (returnSettings) {
                        Text("在「授权完成提醒」通知类别中允许悬浮通知。授权成功、失败或过期时都能收到提醒，显示方式由系统决定。",style=typography.bodySmall)
                        Action("授权完成提醒",Icons.Outlined.Notifications,modifier=Modifier.fillMaxWidth()) {
                            guide.explain(PermissionUse.HeadsUp, settings = true) {
                                NotificationChannels.ensure(context)
                                if (!SystemIntegration.openNotificationSettings(context,NotificationChannels.AUTH))
                                    SystemIntegration.openNotificationSettings(context)
                            }
                        }
                        if (SystemIntegration.isXiaomi(context)) {
                            Text("如需自动返回，可在「其他权限」中允许「后台弹出界面」。如果系统仍限制自动返回，点按通知即可。",style=typography.bodySmall)
                            Action("查看其他权限",Icons.AutoMirrored.Outlined.OpenInNew,modifier=Modifier.fillMaxWidth()) {
                                guide.explain(PermissionUse.Return, settings = true) {
                                    if (!SystemIntegration.openBackgroundStartSettings(context)) model.alert("无法打开权限设置")
                                }
                            }
                        }
                    }
                }
            }
            if (site.provider?.browser == true) {
                Action("网页登录",Icons.Outlined.Language,enabled=!verifying,modifier=Modifier.fillMaxWidth()) {
                    clear()
                    website(Account(site.provider,label.trim().ifBlank { site.label }))
                }
            }
            val manualLabel = if (manual) "返回扫码登录" else if (site == LoginSite.ALI) "使用开放平台令牌" else "手动输入凭据"
            Action(manualLabel,if (manual) Icons.Outlined.QrCode2 else Icons.Outlined.Key,
                enabled=!verifying,modifier=Modifier.fillMaxWidth()) { clear(); manual = !manual }
            if (site.provider != null) {
                Field("显示名称（选填）",label,limit=80) { label=it }
            }
            if (onFallback != null) {
                Action(fallbackLabel.ifBlank { "返回原仓库实现" },Icons.Outlined.SettingsBackupRestore,
                    enabled=!verifying,modifier=Modifier.fillMaxWidth()) {
                    leave()
                    onFallback()
                }
            }
            Row(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                Icon(Icons.Outlined.Lock,null,Modifier.size(16.dp),tint=palette.onSurfaceVariant)
                Text("登录信息只在本机加密保存，不参与双端同步。",color=palette.onSurfaceVariant,style=typography.bodySmall)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Head(site.label,{ leave() })
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f),contentAlignment=Alignment.TopCenter) {
            val wide = maxWidth >= 648.dp && !manual
            val scroll = key(manual,wide) { rememberScrollState() }
            FeedColumn(Modifier.widthIn(max=if (wide) 832.dp else 440.dp).fillMaxWidth().imePadding(),scroll,
                inside=Modifier.padding(horizontal=layout.edge,vertical=10.dp),tvBack=false,
                verticalArrangement=Arrangement.spacedBy(14.dp)) {
                if (wide) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(22.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    ticket(Modifier.weight(1f)); actions(Modifier.weight(1.04f))
                } else {
                    if (!manual) ticket(Modifier.fillMaxWidth())
                    actions(Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(24.dp).windowInsetsPadding(phoneBottom))
            }
        }
    }
}
