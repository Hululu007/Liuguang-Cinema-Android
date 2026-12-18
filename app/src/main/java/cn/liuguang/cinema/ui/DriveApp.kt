package cn.liuguang.cinema.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import cn.liuguang.cinema.data.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

/** Cross-checked against each publisher's public Digital Asset Links. Android 8–11
 * cannot expose per-host verification. Key rotation works via signing lineage on 9+. */
private const val ucPublisher = "bbe2ff269828a0d922498ee87f65afe769c27d62f489d5c19b9cc6c444c80811"
private val aliPublishers = setOf("9829ab3ff912e3cc33d519da65af54f0c5ae8dc0b5fe6b77ce87700019288884")
private val baiduPublishers = setOf(
    "ff01dae39d79db3ccc86dd75233168fbb718ff37fa6d7a4cb6be117ed1b32af2",
    "a2849692699d788121c196ec0b2c93861baf62c7a4d930d01390f8a24e0cc06c",
    "a7e3aed11f2ef4a6c90db40405231c8fdfa4108b7efed605fa65c03dd250fa27")
private val biliPublishers = setOf(
    "93ba270f5521139ecafe4bb638ac5b1198bc548f62d9fd8f8580a079faf5910e",
    "3f94437a010dc70e2340e0c6c27898a95276af5c1382d69a49a8ffc325600ef5")
internal data class DriveApp(val id: String, val publishers: Set<String>)

internal fun LoginSite.clients(): List<DriveApp> = when (this) {
    LoginSite.ALI -> listOf(DriveApp("com.alicloud.databox",aliPublishers))
    LoginSite.QUARK -> listOf(DriveApp("com.quark.browser",setOf(ucPublisher)),DriveApp("com.quark.clouddrive",setOf(ucPublisher)))
    LoginSite.UC -> listOf(DriveApp("com.UCMobile",setOf(ucPublisher)))
    LoginSite.BAIDU -> listOf(DriveApp("com.baidu.netdisk",baiduPublishers), DriveApp("com.baidu.netdisk.samsung",baiduPublishers))
    LoginSite.BILI -> listOf(DriveApp("tv.danmaku.bili",biliPublishers),
        DriveApp("tv.danmaku.bilibilihd",biliPublishers), DriveApp("com.bilibili.app.in",biliPublishers))
}

private val appStoreHosts = setOf("play.google.com","apps.apple.com","app.mi.com","sj.qq.com","www.coolapk.com","coolapk.com")
private fun isDownloadLanding(raw: String): Boolean {
    val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return true
    val host = uri.host?.lowercase().orEmpty()
    val path = uri.path?.lowercase().orEmpty()
    return host in appStoreHosts || host.contains("appstore") || host.contains("download") ||
        path.contains("/download") || path.contains("/appstore") || path.contains("/market")
}

/** Real client links only; never a store/download landing page or generic chooser. */
internal fun LoginSite.destinationLinks(content: String): List<String> {
    val encoded = java.net.URLEncoder.encode(content, "UTF-8").replace("+", "%20")
    val parsed = runCatching { okhttp3.HttpUrl.Companion.run { content.toHttpUrlOrNull() } }.getOrNull()
    val links = ArrayList<String>()
    when (this) {
        LoginSite.BILI -> links.add("bilibili://browser?url=$encoded")
        LoginSite.ALI -> {
            // Direct native confirmation URLs only. The alipan WebView wrapper rejects
            // external pages with "目标地址不在名单范围内", so never wrap the challenge URL.
            if (parsed?.host == "passport.aliyundrive.com") {
                links.add(parsed.newBuilder().host("passport.alipan.com").build().toString())
            }
        }
        LoginSite.QUARK -> {
            // Direct Quark scan-confirm endpoint skips the su.quark.cn shortlink download interstitial.
            val token = parsed?.queryParameter("token").orEmpty()
            val cid = parsed?.queryParameter("client_id").orEmpty().ifBlank { "386" }
            if (parsed?.host == "su.quark.cn" && token.isNotBlank()) {
                links.add(urlParams("https://b.quark.cn/apps/DuJrlezmS/routes/EATJRLSvv",
                    "uc_param_str" to "dsdnfrpfbivesscpgimibtbmnijblauputogpintnwktprchmt",
                    "token" to token, "client_id" to cid))
            }
        }
        LoginSite.UC -> {
            // Direct UC scan_confirm route skips the su.uc.cn shortlink download interstitial.
            val token = parsed?.queryParameter("token").orEmpty()
            val cid = parsed?.queryParameter("client_id").orEmpty().ifBlank { "381" }
            if (parsed?.host == "su.uc.cn" && token.isNotBlank()) {
                links.add(urlParams("https://broccoli.uc.cn/apps/ZY5qIZiK/routes/scan_confirm",
                    "token" to token, "client_id" to cid, "uc_biz_str" to "S:custom|C:titlebar_fix"))
            }
        }
        LoginSite.BAIDU -> {
            links.add("bdnetdisk://n/action.BROWSER?url=$encoded")
            links.add("baiduyun://webview?url=$encoded")
        }
    }
    links.add(content)
    return links.distinct().filterNot(::isDownloadLanding)
}
internal fun LoginSite.destinations(content: String): List<Uri> = destinationLinks(content).map { it.toUri() }

/** Checks whether a verified first-party client is installed on this device. */
internal fun LoginSite.installedClient(context: Context): String? {
    val pm = context.packageManager
    return clients().firstOrNull { it.signedByPublisher(pm) }?.id
}

/** Explicit user-initiated fallback after saving QR to album: opens the verified official client so the user can scan from album. */
internal fun LoginSite.launchVerifiedClient(context: Context): Boolean {
    val pm = context.packageManager
    val pkg = installedClient(context) ?: return false
    val intent = pm.getLaunchIntentForPackage(pkg)?.apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    } ?: return false
    return runCatching { context.startActivity(intent); true }.getOrDefault(false)
}

/** Opens the verified official client's scanner when supported; otherwise launches the verified client itself. */
internal fun LoginSite.openScannerOrClient(context: Context): Boolean {
    val pm = context.packageManager
    if (this == LoginSite.ALI) {
        val pkg = installedClient(context)
        if (pkg != null) {
            for (link in listOf("smartdrive://scan", "alipan://scan")) {
                val base = Intent(Intent.ACTION_VIEW, link.toUri()).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val component = runCatching {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(base, PackageManager.MATCH_DEFAULT_ONLY)
                        .firstOrNull { it.activityInfo?.let { info ->
                            info.packageName == pkg && info.exported && info.enabled && info.applicationInfo.enabled
                        } == true }?.activityInfo?.let { ComponentName(it.packageName, it.name) }
                }.getOrNull() ?: continue
                if (runCatching { context.startActivity(base.setComponent(component)); true }.getOrDefault(false))
                    return true
            }
        }
    }
    return launchVerifiedClient(context)
}

internal fun Provider.loginHost(uri: Uri): Boolean = !server && uri.scheme == "https" &&
    uri.userInfo == null && (uri.port == -1 || uri.port == 443) && uri.host?.lowercase()?.domain(realm) == true

@Suppress("DEPRECATION")
private fun DriveApp.signedByPublisher(pm: PackageManager): Boolean = runCatching {
    val certificates = if (Build.VERSION.SDK_INT >= 28) {
        val info = pm.getPackageInfo(id,PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return false
        if (info.hasMultipleSigners()) return false
        info.signingCertificateHistory
    } else pm.getPackageInfo(id,PackageManager.GET_SIGNATURES).signatures?.takeIf { it.size == 1 }
    certificates?.any { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() in publishers } == true
}.getOrDefault(false)

private fun DriveApp.verifiedHost(context: Context, host: String): Boolean {
    if (Build.VERSION.SDK_INT < 31 || host.isEmpty()) return false
    return runCatching {
        val state = context.getSystemService(DomainVerificationManager::class.java)?.getDomainVerificationUserState(id)
        state?.isLinkHandlingAllowed == true &&
            state.hostToStateMap[host] == DomainVerificationUserState.DOMAIN_STATE_VERIFIED
    }.getOrDefault(false)
}

internal enum class Handoff { SENT, NO_APP, UNSUPPORTED }

/** Only the generated code can supply a destination. Never launch an app homepage,
 * intent from a web page, generic chooser, store or browser fallback. */
internal fun LoginCode.authorize(context: Context): Handoff {
    val pm = context.packageManager
    val host = content.toUri().host.orEmpty()
    return deliver({ app -> app.signedByPublisher(pm) || app.verifiedHost(context,host) },
        { intent ->
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent,PackageManager.MATCH_DEFAULT_ONLY)
                .firstOrNull { it.activityInfo?.let { info ->
                    info.packageName == intent.`package` && info.exported && info.enabled && info.applicationInfo.enabled
                } == true }?.activityInfo?.let { ComponentName(it.packageName,it.name) }
        },context::startActivity)
}

internal fun LoginCode.deliver(trust: (DriveApp) -> Boolean, resolve: (Intent) -> ComponentName?,
                               launch: (Intent) -> Unit): Handoff {
    if (content.isEmpty()) return Handoff.UNSUPPORTED
    val destinations = site.destinations(content)
    var trusted = false
    for (app in site.clients()) {
        if (!trust(app)) continue
        trusted = true
        for (destination in destinations) {
            fun clean() = Intent(Intent.ACTION_VIEW,destination).setPackage(app.id)
            val component = runCatching { resolve(clean()) }.getOrNull()?.takeIf { it.packageName == app.id } ?: continue
            val name = component.className.lowercase()
            if (listOf("download","appstore","market","install").any { it in name }) continue
            if (runCatching { launch(clean().setComponent(component)) }.isSuccess) return Handoff.SENT
        }
    }
    return if (trusted) Handoff.UNSUPPORTED else Handoff.NO_APP
}
