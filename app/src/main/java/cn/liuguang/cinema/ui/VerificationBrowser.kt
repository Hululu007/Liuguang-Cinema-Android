package cn.liuguang.cinema.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.lang.ref.WeakReference
import kotlinx.coroutines.delay

/** An unavailable WebView implementation can throw before the first View exists.
 * Keep the AndroidView owner alive even if creating the child or its renderer fails. */
internal inline fun <T> withBrowserOrNull(block: () -> T): T? = try { block() }
    catch (_: Exception) { null }
    catch (_: LinkageError) { null }

internal class VerificationBrowser(
    private val target: String,
    private val accepts: (Uri) -> Boolean,
    private val acceptsFrame: (Uri) -> Boolean = accepts,
    desktopMode: Boolean = false
) {
    private var manager: CookieManager? = null
    @Volatile private var child: WebView? = null
    @Volatile private var mounted = false
    private var attempt = 0
    private var initialized by mutableStateOf(false)
    private var generation by mutableIntStateOf(0)
    private var error by mutableStateOf("")
    private var loading by mutableStateOf(true)
    var origin by mutableStateOf("")
        private set
    var userAgent = ""
        private set
    var settled by mutableIntStateOf(0)
        private set
    var revision by mutableIntStateOf(0)
        private set
    var desktop by mutableStateOf(desktopMode)
        private set
    val ready get() = initialized && !loading && error.isEmpty() && settled > 0 && child != null
    private val unavailable = "系统网页组件暂时不可用。请启用或更新 Android System WebView 后重试。"

    // Only one first-party login may own the process cookie store. A late cleanup
    // or a renderer callback from a dismissed surface cannot clear a new login.
    // The global slot must not own a WebView or keep its Activity alive.
    // Chromium may still call shouldInterceptRequest on a worker during teardown.
    private val slot = Any()
    private companion object {
        @Volatile var owner = WeakReference<Any>(null)
    }
    private fun owns(view: WebView?) = view != null && mounted && view === child && owner.get() === slot
    private fun allowed(request: WebResourceRequest?) = request != null && withBrowserOrNull {
        if (request.isForMainFrame) accepts(request.url) else acceptsFrame(request.url)
    } == true

    fun cookies(url: String): String {
        if (!ready || !owns(child) || withBrowserOrNull { accepts(Uri.parse(url)) } != true) return ""
        return withBrowserOrNull { manager?.getCookie(url).orEmpty() }.orEmpty()
    }

    private fun start() {
        if (!mounted) return
        val active = owner.get()
        if (active != null && active !== slot) return fail("请先关闭其他验证窗口。")
        owner = WeakReference(slot)
        val ticket = ++attempt
        val ok = withBrowserOrNull {
            val store = CookieManager.getInstance()
            manager = store
            WebStorage.getInstance().deleteAllData()
            store.removeAllCookies {
                if (owner.get() === slot && mounted && attempt == ticket && error.isEmpty()) initialized = true
            }
            true
        }
        if (ok != true) fail(unavailable)
    }

    fun refresh(switchMode: Boolean = false) {
        if (!mounted) return
        ++revision
        releaseChild()
        if (switchMode) desktop = !desktop
        origin = ""
        error = ""
        loading = true
        settled = 0
        generation++
        if (!initialized) start()
    }

    private fun fail(text: String) {
        if (!mounted || error.isNotEmpty()) return
        ++revision
        error = text
        loading = false
    }

    private fun releaseChild(broken: Boolean = false) {
        val view = child ?: return
        child = null
        withBrowserOrNull { (view.parent as? FrameLayout)?.removeView(view) }
        if (!broken) {
            withBrowserOrNull { view.stopLoading() }
            withBrowserOrNull { view.clearCache(false) }
        }
        withBrowserOrNull { view.destroy() }
    }

    private fun close() {
        mounted = false
        attempt++
        releaseChild()
        initialized = false
        loading = true
        settled = 0
        origin = ""
        userAgent = ""
        error = ""
        if (owner.get() === slot) {
            owner.clear()
            withBrowserOrNull { manager?.removeAllCookies(null) }
            withBrowserOrNull { WebStorage.getInstance().deleteAllData() }
        }
        manager = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(ctx: Context): FrameLayout {
        val frame = FrameLayout(ctx)
        val ok = withBrowserOrNull {
            check(accepts(Uri.parse(target)) && mounted && owner.get() === slot)
            val web = WebView(ctx)
            child = web
            web.isSaveEnabled = false
            web.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                if (desktop) {
                    val version = Regex("""Chrome/[0-9.]+""").find(userAgentString.orEmpty())?.value.orEmpty()
                    userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $version Safari/537.36"
                }
                this@VerificationBrowser.userAgent = userAgentString.orEmpty()
            }
            manager?.setAcceptThirdPartyCookies(web,false)
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return !owns(view) || !allowed(request)
                }
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    if (owns(view) && allowed(request)) return null
                    return WebResourceResponse("text/plain","UTF-8",null)
                }
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!owns(view)) return
                    val address = url?.let(Uri::parse)
                    if (address == null || withBrowserOrNull { accepts(address) } != true) {
                        withBrowserOrNull { view?.stopLoading() }
                        fail("已阻止跳到非验证网站。")
                        return
                    }
                    origin = address.host.orEmpty()
                    loading = true
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!owns(view) || error.isNotEmpty() || url.isNullOrBlank()) return
                    if (withBrowserOrNull { accepts(Uri.parse(url)) } != true) return
                    loading = false
                    settled++
                }
                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, failure: WebResourceError?) {
                    if (owns(view) && request?.isForMainFrame == true)
                        fail("网页加载失败，请检查网络和系统时间后重试。")
                }
                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?) {
                    if (owns(view) && request?.isForMainFrame == true && (response?.statusCode ?: 0) in 500..599)
                        fail("验证服务暂时不可用，请稍后重试。")
                }
                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    if (owns(view)) {
                        releaseChild(broken=true)
                        fail("验证页面已中断。可重新打开，原来的操作已保留。")
                    }
                    return true
                }
            }
            frame.addView(web,FrameLayout.LayoutParams(-1,-1))
            web.loadUrl(target)
            true
        }
        if (ok != true) { releaseChild(); fail(unavailable) }
        return frame
    }

    @Composable fun Content(modifier: Modifier) {
        DisposableEffect(this) {
            mounted = true
            start()
            onDispose { close() }
        }
        LaunchedEffect(generation,loading) {
            if (loading) {
                delay(30_000)
                if (loading) fail("验证网页加载超时，请检查网络后重试。")
            }
        }
        Box(modifier,contentAlignment=Alignment.Center) {
            if (error.isNotEmpty()) {
                Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(12.dp)) {
                    Text(error,style=typography.bodyMedium)
                    OutlinedButton({ refresh() }) { Text("重新打开") }
                }
            } else if (initialized) key(generation) {
                AndroidView(factory=::create,modifier=Modifier.fillMaxSize(),onRelease={ frame ->
                    if (child?.parent === frame) releaseChild()
                })
            }
            if (loading) LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth())
        }
    }
}
