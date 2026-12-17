package cn.liuguang.cinema.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import cn.liuguang.cinema.BiliVerificationRequest
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.forUser
import cn.liuguang.cinema.data.label
import kotlinx.coroutines.*

/**
 * Isolated in-app official verification surface for Bilibili anti-bot challenges.
 * Keeps navigation strictly within Bilibili and official CAPTCHA hosts, captures
 * the verified session cookies in memory, wipes WebView storage on exit, and
 * automatically resumes the blocked request.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun BiliVerificationSheet(model: CinemaModel, request: BiliVerificationRequest) = key(request) {
    val scope = rememberCoroutineScope()
    val manager = remember { CookieManager.getInstance() }
    var ready by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    var pageOrigin by remember { mutableStateOf("正在加载 B 站官方验证页面…") }
    var status by remember { mutableStateOf("请在下方页面中完成安全验证，通过后将自动返回并继续加载。") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var userAgent by remember { mutableStateOf("") }
    var pageSettled by remember { mutableIntStateOf(0) }

    fun collectCookies(): String {
        val merged = linkedMapOf<String, String>()
        val targets = listOf(
            "https://www.bilibili.com/",
            "https://api.bilibili.com/",
            "https://search.bilibili.com/",
            "https://space.bilibili.com/",
            request.url
        )
        for (target in targets) {
            val raw = manager.getCookie(target).orEmpty()
            for (part in raw.split(';')) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) merged[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun tryComplete(manual: Boolean) {
        if (checking || done) return
        val cookie = collectCookies()
        if (cookie.isBlank()) {
            if (manual) status = "尚未检测到 B 站验证会话，请等待页面加载完成并完成验证后再试。"
            return
        }
        if (!manual && !cookie.contains("buvid3=", true) &&
            !cookie.contains("bili_ticket=", true) && !cookie.contains("SESSDATA=", true)) {
            return
        }
        checking = true
        if (manual) status = "正在复核验证状态…"
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    model.completeBiliVerification(cookie, userAgent, request.query)
                }
                ensureActive()
                if (ok) {
                    done = true
                    status = "验证已通过，正在返回并重新加载…"
                    val callback = request.onVerified
                    model.dismissBiliVerification()
                    callback()
                } else if (manual) {
                    status = "B 站仍提示需要验证，请在页面中完成滑块或安全校验后再点一次「我已完成验证」。"
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                if (manual) status = ex.forUser()
            } finally {
                if (isActive && !done) checking = false
            }
        }
    }

    DisposableEffect(Unit) {
        manager.removeAllCookies { ready = true }
        onDispose {
            runCatching {
                manager.removeAllCookies(null)
                manager.flush()
                WebStorage.getInstance().deleteAllData()
            }
        }
    }

    LaunchedEffect(pageSettled, ready) {
        if (!ready || pageSettled == 0 || done) return@LaunchedEffect
        delay(900)
        repeat(6) {
            if (!isActive || done) return@LaunchedEffect
            tryComplete(manual = false)
            delay(1800)
        }
    }

    Surface(Modifier.fillMaxSize().background(palette.background), color = palette.background) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            BackHandler(enabled = !checking) { model.dismissBiliVerification() }
            Head("B 站官方安全验证", { if (!checking) model.dismissBiliVerification() }) {
                Tool(Icons.Outlined.Refresh, "刷新页面") {
                    webViewRef?.reload()
                }
            }
            Text(
                pageOrigin,
                Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                style = typography.labelMedium,
                color = palette.onSurfaceVariant
            )
            Text(
                status,
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = typography.bodySmall,
                color = palette.onSurfaceVariant
            )
            if (checking || !ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (ready) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            val desktopUa =
                                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Mobile Safari/537.36"
                            settings.userAgentString = desktopUa
                            userAgent = desktopUa
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            manager.setAcceptCookie(true)
                            manager.setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                                    val uri = req.url ?: return true
                                    val scheme = uri.scheme?.lowercase().orEmpty()
                                    if (scheme != "https" && scheme != "http") return true
                                    return !isAllowedBiliVerifyHost(uri.host.orEmpty())
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    pageOrigin = "当前页面 · ${url.label()}"
                                    pageSettled++
                                }
                            }
                            loadUrl(request.url)
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onRelease = {
                        webViewRef = null
                        it.stopLoading()
                        it.clearCache(true)
                        it.destroy()
                    }
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TextButton(
                    onClick = { model.dismissBiliVerification() },
                    enabled = !checking
                ) { Text("取消") }
                Action(
                    if (checking) "正在核对验证…" else "我已完成验证",
                    Icons.Outlined.VerifiedUser,
                    primary = true,
                    enabled = ready && !checking && !done,
                    modifier = Modifier.weight(1f)
                ) { tryComplete(manual = true) }
            }
        }
    }
}

internal fun isAllowedBiliVerifyHost(host: String): Boolean {
    val clean = host.lowercase().trimEnd('.')
    if (clean.isEmpty()) return false
    val allowed = listOf(
        "bilibili.com",
        "hdslb.com",
        "bilivideo.com",
        "biliapi.net",
        "b23.tv",
        "geetest.com",
        "gtimg.com",
        "gtimg.cn"
    )
    return allowed.any { domain -> clean == domain || clean.endsWith(".$domain") }
}
