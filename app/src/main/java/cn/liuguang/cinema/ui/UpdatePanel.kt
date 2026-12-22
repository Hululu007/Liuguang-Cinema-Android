package cn.liuguang.cinema.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen
import cn.liuguang.cinema.data.*
import java.util.Locale
import kotlinx.coroutines.*

private fun amount(bytes: Long) = when {
    bytes >= 1024L*1024 -> String.format(Locale.ROOT,"%.1f MB",bytes/1048576.0)
    else -> "${bytes/1024} KB"
}

@Composable internal fun UpdatePanel(model: CinemaModel, initial: FocusRequester, qr: () -> Unit) {
    val updates = model.updates
    val status by updates.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tv = LocalLayout.current.tv
    val state = status
    val offer = state.offer
    val note = state.progress
    val active = state.stage
    val guide = rememberPermissionGuide(active)
    fun allowed() = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    var canInstall by remember(active) { mutableStateOf(active==UpdateStage.Ready && allowed()) }
    androidx.lifecycle.compose.LifecycleResumeEffect(active) {
        if (active==UpdateStage.Ready) canInstall=allowed()
        onPauseOrDispose { }
    }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        canInstall = allowed()
        if (!canInstall) model.alert("尚未允许此来源，安装包已保留")
    }
    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Action(if (active == UpdateStage.Check) "取消检查" else "检查更新",Icons.Outlined.Update,
            !state.busy && offer == null,tv || !state.busy || active==UpdateStage.Check,
            modifier=if(tv) Modifier.focusRequester(initial) else Modifier) {
            if (active == UpdateStage.Check) updates.pause() else if (!state.busy) updates.check()
        }
        if (tv) Action("扫码查看发布页",Icons.Outlined.QrCode,onClick=qr)
        else Action(if(offer==null) "前往发布页" else "查看新版本",Icons.AutoMirrored.Outlined.OpenInNew) {
            launchBrowser(context, model, if (offer==null) ReleaseSource.WEB else "${ReleaseSource.WEB}/tag/${offer.tag}")
        }
    }
    val rev by model.store.revision.collectAsState()
    val autoEnabled = remember(rev) { model.store.flag(AUTO_UPDATE_KEY, true) && !model.store.flag(NEVER_CHECK_UPDATE_KEY) }
    val skippedCode = remember(rev) { model.store.string(SKIPPED_UPDATE_KEY).toIntOrNull() ?: 0 }
    val neverCheck = remember(rev) { model.store.flag(NEVER_CHECK_UPDATE_KEY) }
    Toggle("启动时自动检查更新",
        if (neverCheck) "已选择永不检查，开启后将恢复启动静默检查" else "默认开启；无痕或离线时跳过，冷启动静默检查一次",
        autoEnabled) { on ->
        model.store.put(AUTO_UPDATE_KEY, on)
        if (on) model.store.put(NEVER_CHECK_UPDATE_KEY, false)
    }
    if (skippedCode > 0 || neverCheck) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                when {
                    neverCheck && skippedCode > 0 -> "已开启永不检查，并跳过版本码 $skippedCode"
                    neverCheck -> "已开启永不检查，仍可手动点「检查更新」"
                    else -> "已跳过旧弹窗版本（$skippedCode），更高版本仍会提示"
                },
                Modifier.weight(1f),
                style = typography.bodySmall,
                color = palette.onSurfaceVariant
            )
            TextButton({
                model.store.put(SKIPPED_UPDATE_KEY, null)
                model.store.put(NEVER_CHECK_UPDATE_KEY, false)
                model.store.put(AUTO_UPDATE_KEY, true)
                model.alert("已恢复版本升级弹窗提示")
            }, Modifier.focusRing(controlRadius)) { Text("恢复提示") }
        }
    }
    if (active==UpdateStage.Check) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (offer==null && state.message.isNotBlank()) Text(state.message)
    if (offer!=null) Panel {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val size = note?.total?.takeIf { it>0 } ?: offer.size
        Text("流光影院 ${offer.version.name}"+if (size>0) " · ${amount(size)}" else "",
            style=typography.titleMedium)
        if (active != UpdateStage.Offer) Text(state.message,style=typography.bodyMedium,
            color=if (active==UpdateStage.Error) palette.error else palette.onSurfaceVariant)
        if (active==UpdateStage.Download || active==UpdateStage.Paused || active==UpdateStage.Verify) {
            if (note!=null && note.total>0) {
                val fraction=(note.saved.toFloat()/note.total).coerceIn(0f,1f)
                LinearProgressIndicator(progress={ fraction },modifier=Modifier.fillMaxWidth())
                Text("${(fraction*100).toInt()}% · ${amount(note.saved)}"+
                    if (note.bytesPerSecond>0 && active==UpdateStage.Download) " · ${amount(note.bytesPerSecond)}/s" else "",
                    style=typography.labelMedium)
            } else if (active!=UpdateStage.Paused) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        when (active) {
            UpdateStage.Download -> Action("暂停下载",Icons.Outlined.Pause) { updates.pause() }
            UpdateStage.Verify -> Unit
            UpdateStage.Ready -> {
                Text(if (canInstall) "由系统确认覆盖安装，保留现有数据。" else
                    "允许流光影院发起安装后，返回这里点「安装更新」。也可以改用发布页下载。",style=typography.bodySmall)
                Action(if (canInstall) "安装更新" else "允许此来源",Icons.Outlined.SystemUpdate,true) {
                    if (!allowed()) {
                        canInstall=false
                        guide.explain(PermissionUse.Install, settings = true) {
                            runCatching { grant.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                ("package:"+context.packageName).toUri())) }
                                .onFailure {
                                    if (!cn.liuguang.cinema.platform.SystemIntegration.openApplicationSettings(context))
                                        model.alert(if (tv) "系统不允许在此更新，可用手机扫码查看发布页" else "系统未开放安装设置，可前往发布页")
                                }
                        }
                    } else scope.launch {
                        val apk=updates.verifiedFile() ?: return@launch
                        if (model.screen==Screen.About && isActive)
                            runCatching { context.startActivity(UpdateInstaller.intent(context,apk)) }
                                .onFailure { model.alert("系统未能打开安装包，请前往发布页") }
                    }
                }
            }
            else -> {
                Text("国内加速会比较五条加速线路和 GitHub 直连。只传输公开安装包，下载后核对官方摘要和签名。",
                    style=typography.bodySmall,color=palette.onSurfaceVariant)
                FlowRow(horizontalArrangement=Arrangement.spacedBy(7.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    val paused=active==UpdateStage.Paused
                    Action(if (paused && !state.direct) "继续加速下载" else "国内加速下载",
                        Icons.Outlined.Download,!paused || !state.direct) { updates.download(false) }
                    Action(if (paused && state.direct) "继续直连下载" else "GitHub 直连",
                        primary=paused && state.direct) { updates.download(true) }
                }
            }
        }
        }
    }
    if (state.dnsProblem) PublicDnsPreference(model)
}

@Composable internal fun UpdateOfferDialog(model: CinemaModel, offer: UpdateOffer) {
    val context = LocalContext.current
    val tv = LocalLayout.current.tv
    val primary = remember { FocusRequester() }
    CinemaSheet("发现新版本 · v${offer.version.name}", { model.dismissUpdateDialog() }) {
        if (tv) TvInitialFocus(primary)
        Column(
            Modifier.fillMaxWidth().testTag("update-offer-dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "当前版本 v${BuildConfig.VERSION_NAME}  →  最新版本 v${offer.version.name}" +
                    if (offer.size > 0) "  ·  ${amount(offer.size)}" else "",
                style = typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = palette.secondary
            )
            if (offer.notes.isNotBlank()) {
                Panel {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(offer.notes, style = typography.bodyMedium, color = palette.onSurface)
                    }
                }
            } else {
                Text(
                    "检测到新的官方正式版安装包。支持国内加速下载并校验官方 SHA-256 摘要与签名，覆盖安装保留全部数据。",
                    style = typography.bodyMedium,
                    color = palette.onSurfaceVariant
                )
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Action("立即更新", Icons.Outlined.SystemUpdate, true, modifier = Modifier.focusRequester(primary).testTag("update-now")) {
                    model.startUpdateFromDialog(direct = false)
                }
                if (!tv) Action("查看发布页", Icons.AutoMirrored.Outlined.OpenInNew) {
                    model.dismissUpdateDialog()
                    launchBrowser(context, model, "${ReleaseSource.WEB}/tag/${offer.tag}")
                }
                Action("稍后再说", Icons.Outlined.Schedule, modifier = Modifier.testTag("update-later")) {
                    model.dismissUpdateDialog()
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(
                    { model.skipUpdateVersion(offer) },
                    Modifier.focusRing(controlRadius).testTag("update-skip-version")
                ) { Text("跳过此版本") }
                TextButton(
                    { model.neverCheckUpdates() },
                    Modifier.focusRing(controlRadius).testTag("update-never-check")
                ) { Text("永不检查", color = palette.onSurfaceVariant) }
            }
        }
    }
}
