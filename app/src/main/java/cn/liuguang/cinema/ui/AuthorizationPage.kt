package cn.liuguang.cinema.ui

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.SystemIntegration
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlinx.coroutines.*
import java.io.IOException
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

internal object QrAlbum {
    fun fileName(site: String, now: Long = System.currentTimeMillis()): String {
        val clean = site.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(24).ifBlank { "qr" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now))
        return "liuguang-$clean-$stamp.png"
    }
    private fun bitmap(code: LoginCode): Bitmap? =
        if (code.png != null) BitmapFactory.decodeByteArray(code.png, 0, code.png.size)
        else runCatching { BarcodeEncoder().encodeBitmap(code.content, BarcodeFormat.QR_CODE, 720, 720) }.getOrNull()
    suspend fun save(context: Context, code: LoginCode, site: String): Uri = withContext(Dispatchers.IO) {
        val image = bitmap(code) ?: throw UserProblem("二维码图片生成失败，请刷新后重试")
        val resolver = context.contentResolver
        val name = fileName(site)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/LiuguangCinema")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw UserProblem("无法写入相册")
            try {
                resolver.openOutputStream(uri)?.use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    ?: throw UserProblem("无法写入相册")
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
        } else {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                throw SecurityException("missing storage permission")
            val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LiuguangCinema")
            if (!folder.exists() && !folder.mkdirs()) throw UserProblem("无法写入相册")
            val file = File(folder, name)
            FileOutputStream(file).use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.TITLE, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri ?: Uri.fromFile(file)
        }
    }
}

@Composable private fun LoginGraphic(code: LoginCode?, site: LoginSite, waiting: Boolean) {
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null,code) {
        value = null
        if (code != null) value = withContext(Dispatchers.Default) {
            if (code.png != null) BitmapFactory.decodeByteArray(code.png,0,code.png.size).asImageBitmap()
            else BarcodeEncoder().encodeBitmap(code.content,BarcodeFormat.QR_CODE,620,620).asImageBitmap()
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
    complete: (LoginStep) -> Unit
) = key(site) {
    val context = LocalContext.current
    val layout = LocalLayout.current
    var label by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var submit by remember { mutableIntStateOf(0) }
    var generation by remember { mutableIntStateOf(0) }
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
    var seconds by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf("") }
    var pendingSave by remember { mutableStateOf<LoginCode?>(null) }
    var pendingOpenClient by remember { mutableStateOf(false) }
    val installedPkg = remember(site, context) { site.installedClient(context) }
    val scope = rememberCoroutineScope()
    var requestStorage: (() -> Unit)? = null
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) hint = "未允许通知权限，仍可在切回应用后查看授权结果"
    }
    fun ensureNotificationPermission() {
        if (askedNotification) return
        if (Build.VERSION.SDK_INT >= 33 && !SystemIntegration.notificationPermissionGranted(context)) {
            askedNotification = true
            runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                .onFailure { hint = "请在系统设置中允许通知权限，以便授权完成后弹出返回提示" }
        }
    }
    fun saveQr(target: LoginCode, launchAfter: Boolean = false) {
        if (saving) return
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
        scope.launch {
            try {
                QrAlbum.save(context, target, site.clientName)
                if (launchAfter && site.openScannerOrClient(context)) {
                    returned = true
                    saveMessage = if (site == LoginSite.ALI)
                        "二维码已存相册并打开${site.clientName}扫一扫，请在客户端确认；授权后将立即通知并返回"
                    else
                        "二维码已存相册并打开${site.clientName}，请点「扫一扫 → 相册」确认；授权后将立即通知返回"
                } else {
                    saveMessage = "已保存到相册，可用${site.clientName}扫一扫选图授权"
                }
                hint = saveMessage
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                issue = if (ex is SecurityException) "需要存储权限才能保存二维码到相册" else ex.forUser()
            } finally { saving = false }
        }
    }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingSave
        val launchAfter = pendingOpenClient
        pendingSave = null; pendingOpenClient = false
        if (granted && target != null) saveQr(target, launchAfter) else issue = "未允许存储权限，无法保存二维码到相册"
    }
    requestStorage = { storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
    val deliver by rememberUpdatedState(complete)
    val session = remember(generation,manual) { LoginSession(site) }
    fun clear() {
        generation++
        FocusIslandNotifier.cancelAuthCompleteIsland(context)
        code = null; verifying = false; returned = false; connectedName = ""; completed = false
        issue = ""; hint = ""; status = ""; seconds = 0; submit = 0; token = ""; saveMessage = ""; pendingSave = null
    }
    fun leave() { clear(); exit() }
    BackHandler { if (manual && !verifying) { clear(); manual=false } else leave() }
    LifecycleResumeEffect(Unit) {
        inForeground = true
        FocusIslandNotifier.cancelAuthCompleteIsland(context)
        if (code != null) seconds = ((session.remaining() + 999) / 1000).toInt()
        if (returned) {
            returned = false
            hint = if (connectedName.isNotBlank() && completed) "已连接 $connectedName"
                else "正在核对授权结果，未确认时仍可扫码。"
            if (connectedName.isNotBlank() && completed) runCatching {
                Toast.makeText(context.applicationContext, "已连接 $connectedName", Toast.LENGTH_SHORT).show()
            }
        }
        onPauseOrDispose { inForeground = false }
    }
    DisposableEffect(Unit) {
        onDispose { if (!completed) FocusIslandNotifier.cancelAuthCompleteIsland(context) }
    }
    LaunchedEffect(session,code) {
        if (code == null) return@LaunchedEffect
        while (isActive && session.remaining() > 0) {
            seconds = ((session.remaining()+999)/1000).toInt()
            delay(500)
        }
        seconds = 0
    }
    LaunchedEffect(session,submit) {
        val current = generation
        fun checkPage() { if (generation != current) throw CancellationException() }
        suspend fun save(result: LoginStep) {
            checkPage()
            verifying = true; code = null; hint = ""; status = "正在验证账号"
            val verified = if (result is LoginStep.Drive) {
                val fallbackName = result.account.name.ifBlank { site.label }
                val account = Servers.verify(result.account.copy(name=label.trim().ifBlank { fallbackName }))
                LoginStep.Drive(account)
            } else result
            checkPage()
            val verifiedName = when (verified) {
                is LoginStep.Drive -> verified.account.name
                is LoginStep.Bili -> verified.profile.name
                else -> ""
            }
            connectedName = verifiedName
            completed = true
            // Fire four-fold return and prompt guarantees BEFORE deliver() unmounts this page.
            if (!inForeground) {
                FocusIslandNotifier.showAuthCompleteIsland(context, model.store, site.clientName, verifiedName)
                runCatching {
                    Toast.makeText(context.applicationContext,
                        "${site.clientName}授权成功！点击顶部通知或切回流光影院即可使用",
                        Toast.LENGTH_LONG).show()
                }
                SystemIntegration.vibrateAuthComplete(context)
                SystemIntegration.returnToApp(context)
            }
            // Save immediately; never wait for the authorization page to resume.
            deliver(verified)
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
                        val result = if (site == LoginSite.BILI)
                            LoginStep.Bili(BiliSessionCheck.verify(credential), credential)
                        else LoginStep.Drive(Account(requireNotNull(site.provider), site.label, secret = credential))
                        save(result)
                    }
                    return@launch
                }
                status = "正在生成二维码"
                val challenge = session.start()
                checkPage()
                seconds = ((session.remaining()+999)/1000).toInt()
                code = challenge
                status = "等待扫码"
                var failures = 0
                while (isActive) {
                    if (session.remaining() <= 0) codeExpired()
                    delay(1200L + failures * 1000L)
                    checkPage()
                    if (session.remaining() <= 0) codeExpired()
                    val result = try { session.poll() } catch (error: IOException) {
                        checkPage()
                        if (++failures > 3) throw error
                        status = "网络波动，正在重试"
                        continue
                    }
                    checkPage()
                    failures = 0
                    when (result) {
                        LoginStep.Waiting -> status = "等待扫码"
                        LoginStep.Scanned -> { hint = ""; status = "已扫码，请在客户端确认" }
                        else -> { save(result); break }
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (generation == current) {
                    code = null; hint = ""; status = ""
                    issue = error.forUser()
                }
            } finally { if (generation == current) verifying = false }
        }
        try { job.join() } finally { job.cancel() }
    }
    @Composable fun ticket(modifier: Modifier) {
        Column(modifier.glass(largeRadius,Optic.Standard).padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally,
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
                Text(if (installedPkg != null) "已检测到本机${site.clientName}，可一键直达授权页，或保存二维码用客户端扫一扫。"
                    else "用另一台设备打开${site.clientName}扫一扫，或保存二维码到相册扫码授权。", style=typography.bodyMedium)
                Action("用${site.clientName}授权",Icons.AutoMirrored.Outlined.OpenInNew,true,
                    !verifying && code != null && seconds > 0,Modifier.fillMaxWidth()) {
                    val challenge = code
                    if (challenge != null && session.remaining() > 0) {
                        if (installedPkg != null) ensureNotificationPermission()
                        hint = when (challenge.authorize(context)) {
                            Handoff.SENT -> {
                                returned = true
                                "已跳转至${site.clientName}授权页。客户端确认后将弹出顶部通知并尽量自动返回流光影院"
                            }
                            Handoff.NO_APP -> "未找到已验证的${site.clientName}，请保存二维码到相册并用客户端扫一扫，或用另一台设备扫码。"
                            Handoff.UNSUPPORTED -> if (site == LoginSite.ALI) {
                                saveQr(challenge, launchAfter = true)
                                "已自动保存阿里云盘二维码并打开扫一扫，请在客户端确认授权；完成后将自动通知并返回"
                            } else {
                                "此版本的${site.clientName}不支持直达授权页，可点击下方「保存并打开客户端」从相册扫码。"
                            }
                        }
                    }
                }
                if (installedPkg != null && code != null && seconds > 0 && !verifying) {
                    Action("保存二维码并打开${site.clientName}", Icons.Outlined.QrCodeScanner, false,
                        !saving, Modifier.fillMaxWidth()) {
                        ensureNotificationPermission()
                        code?.let { saveQr(it, launchAfter = true) }
                    }
                }
                if (hint.isNotEmpty()) Text(hint,style=typography.bodySmall,color=palette.onSurfaceVariant,
                    modifier=Modifier.semantics { liveRegion=LiveRegionMode.Polite })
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
            Column(Modifier.widthIn(max=if (wide) 832.dp else 440.dp).fillMaxWidth().verticalScroll(scroll)
                .imePadding().padding(horizontal=layout.edge,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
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
