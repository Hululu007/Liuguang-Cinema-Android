package cn.liuguang.cinema.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.data.Provider
import cn.liuguang.cinema.data.domain

internal data class DriveApp(val id: String, val label: String, val browser: Boolean = false)

internal fun Provider.clients() = when (this) {
    Provider.ALI -> listOf(DriveApp("com.alicloud.databox","阿里云盘"))
    Provider.QUARK -> listOf(DriveApp("com.quark.clouddrive","夸克网盘"),DriveApp("com.quark.browser","夸克",true))
    Provider.UC -> listOf(DriveApp("com.UCMobile","UC 浏览器",true))
    Provider.BAIDU -> listOf(DriveApp("com.baidu.netdisk","百度网盘"))
    else -> emptyList()
}

private fun PackageManager.front(app: DriveApp): Intent? =
    (getLaunchIntentForPackage(app.id) ?: getLeanbackLaunchIntentForPackage(app.id))
        ?.takeIf { it.component?.packageName == app.id }

/** A fresh intent with no account data, incoming intent flags, extras, or redirect target. */
internal fun Provider.startApp(context: Context): DriveApp? =
    openClient({ context.packageManager.front(it) }) { context.startActivity(it) }

internal fun Provider.openClient(resolve: (DriveApp) -> Intent?, launch: (Intent) -> Unit): DriveApp? {
    for (app in clients()) {
        val main = runCatching { resolve(app) }.getOrNull()?.takeIf { it.component?.packageName == app.id } ?: continue
        if (app.browser) {
            val site = Intent(Intent.ACTION_VIEW, web.toUri()).setPackage(app.id).addCategory(Intent.CATEGORY_BROWSABLE)
            if (runCatching { launch(site) }.isSuccess) return app
        }
        val front = Intent(Intent.ACTION_MAIN).setComponent(main.component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { launch(front) }.isSuccess) return app
    }
    return null
}

// Keep authentication within the first-party site. An app handoff is permitted only
// for a verified HTTPS login link selected by the user on that site. Never forward
// an intent: payload, javascript: URL, custom scheme or unverified redirect.
internal fun Provider.loginHost(uri: Uri): Boolean = !server && uri.scheme == "https" &&
    uri.userInfo == null && (uri.port == -1 || uri.port == 443) && uri.host?.lowercase()?.domain(realm) == true

internal fun Provider.tryVerifiedLogin(context: Context, current: Uri, url: Uri): Boolean {
    if (Build.VERSION.SDK_INT < 31 || !loginHost(current) || !loginHost(url)) return false
    val host = url.host ?: return false
    if (listOf("login","authorize","passport").none { it in host.lowercase() || it in url.path.orEmpty().lowercase() }) return false
    val manager = context.getSystemService(DomainVerificationManager::class.java) ?: return false
    return clients().any { app ->
        runCatching {
            val state = manager.getDomainVerificationUserState(app.id)
            if (state?.isLinkHandlingAllowed != true ||
                state.hostToStateMap[host] != DomainVerificationUserState.DOMAIN_STATE_VERIFIED) return@runCatching false
            context.startActivity(Intent(Intent.ACTION_VIEW,url).setPackage(app.id).addCategory(Intent.CATEGORY_BROWSABLE))
            true
        }.getOrDefault(false)
    }
}

@Composable internal fun DriveAppAction(provider: Provider, enabled: Boolean, onReturn: () -> Unit = {}) {
    val context = LocalContext.current
    var launched by remember(provider) { mutableStateOf<DriveApp?>(null) }
    var left by remember(provider) { mutableStateOf(false) }
    var note by remember(provider) { mutableStateOf("") }
    val returned by rememberUpdatedState(onReturn)
    LifecycleResumeEffect(provider) {
        val app = launched
        if (left && app != null) {
            left = false
            launched = null
            note = if (provider == Provider.ALI) "已从${app.label}返回。使用开放平台令牌连接个人网盘。"
                else "已从${app.label}返回。请继续在官网确认并连接账号。"
            returned()
        }
        onPauseOrDispose { if (launched != null) left = true }
    }
    val label = if (provider == Provider.UC) "UC 浏览器" else provider.label
    Action("打开${label}登录", Icons.AutoMirrored.Outlined.OpenInNew, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        val opened = provider.startApp(context)
        launched = opened
        note = if (opened != null) "" else when (provider) {
            Provider.ALI -> "未找到可打开的阿里云盘。可直接使用开放平台令牌。"
            Provider.QUARK -> "未找到夸克网盘或夸克，可继续网页登录。"
            else -> "未找到可打开的$label，可继续网页登录。"
        }
    }
    if (note.isNotBlank()) Text(note,style = typography.bodySmall,color = palette.onSurfaceVariant)
}
