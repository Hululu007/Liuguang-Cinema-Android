package cn.liuguang.cinema.catalog

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import cn.liuguang.cinema.data.SniffRule
import cn.liuguang.cinema.data.absolute
import cn.liuguang.cinema.data.web
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import kotlin.coroutines.resume

/** Result of a bounded, isolated WebView sniff. */
data class Sniffed(val url: String, val headers: Map<String, String> = emptyMap(), val userAgent: String = "")

/** Controlled 12 second headless WebView sniffer for real media URLs and headers. */
object WebSniffer {
    const val DEFAULT_TIMEOUT = 12_000L
    private val media = Regex(
        """(?i)\.(?:m3u8?|mpd|mp4|m4v|mov|webm|flv|mkv|ts)(?:[?#]|$)|/(?:m3u8|playlist)(?:[/?#]|$)""")
    private val staticFile = Regex(
        """(?i)\.(?:js|css|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|eot|html?|php)(?:[?#]|$)""")
    private val urlPattern = Regex("""https?://[^\s"'<>\\]+""")

    fun isMediaUrl(url: String): Boolean {
        val value = url.trim()
        if (!value.web() || staticFile.containsMatchIn(value)) return false
        if (media.containsMatchIn(value)) return true
        return value.contains(".m3u8", true) || value.contains(".mp4", true)
    }

    private fun hostMatches(host: String, pattern: String): Boolean {
        val target = host.lowercase().trimEnd('.')
        val raw = pattern.trim().lowercase().trimStart('.')
        if (raw.isEmpty()) return true
        if (raw.toHttpUrlHost() && target == raw) return true
        return target == raw || target.endsWith(".$raw") || raw == "*"
    }

    private fun String.toHttpUrlHost(): Boolean = startsWith("www.") || contains('.')

    private fun ruleMatches(url: String, rule: SniffRule): Boolean {
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        if (rule.hosts.isNotEmpty() && rule.hosts.none { hostMatches(host, it) }) return false
        if (rule.regex.isNotEmpty() && rule.regex.none { pattern ->
                runCatching { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(url) }.getOrDefault(false)
            }) return false
        if (rule.exclude.any { pattern ->
                runCatching { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(url) }.getOrDefault(false)
            }) return false
        return true
    }

    fun matchingRule(url: String, rules: List<SniffRule>): SniffRule? =
        rules.firstOrNull { ruleMatches(url, it) }

    fun shouldSniff(url: String, rules: List<SniffRule>): Boolean {
        if (!url.web()) return false
        if (rules.isEmpty()) return true
        return matchingRule(url, rules) != null
    }

    fun extractMedia(text: String, base: String = ""): String? {
        if (text.isBlank()) return null
        val decoded = text.replace("\\/", "/").replace("\\u002F", "/", true)
        val explicit = Regex("""(?is)<(?:video|source)[^>]+?(?:src|data-src)\s*=\s*["']([^"']+)["']""")
            .findAll(decoded).map { it.groupValues[1] }.firstOrNull { candidate ->
                val resolved = resolve(base, candidate)
                resolved.web() && !staticFile.containsMatchIn(resolved)
            }
        if (explicit != null) return resolve(base, explicit)
        val candidates = urlPattern.findAll(decoded).map { it.value.trimEnd(',', ';', ')', ']', '}', '"', '\'') }
            .map { resolve(base, it) }.filter { isMediaUrl(it) }.toList()
        return candidates.firstOrNull { it.contains(".m3u8", true) } ?: candidates.firstOrNull()
    }

    private fun resolve(base: String, value: String): String {
        val raw = value.trim()
        if (raw.isBlank() || raw.startsWith("data:", true) || raw.startsWith("blob:", true)) return ""
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        if (raw.startsWith("//")) return "https:$raw"
        if (base.web()) return absolute(base, raw)
        return raw
    }

    /** Returns null when no WebView/main looper is available (for example JVM tests). */
    suspend fun sniff(context: Context, url: String, headers: Map<String, String> = emptyMap(),
                      rules: List<SniffRule> = emptyList(), timeoutMs: Long = DEFAULT_TIMEOUT): Sniffed? {
        if (!shouldSniff(url, rules)) return null
        return try {
            withTimeoutOrNull(timeoutMs.coerceIn(500L, 20_000L)) {
                sniffInternal(context, url, headers)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Throwable) { null }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun sniffInternal(context: Context, url: String, headers: Map<String, String>): Sniffed? =
        suspendCancellableCoroutine { continuation ->
            val main = Handler(Looper.getMainLooper())
            var web: WebView? = null
            var done = false
            fun finish(result: Sniffed?) {
                if (done) return
                done = true
                main.post {
                    runCatching {
                        web?.stopLoading()
                        web?.destroy()
                    }
                }
                if (continuation.isActive) continuation.resume(result)
            }
            continuation.invokeOnCancellation {
                done = true
                main.post { runCatching { web?.stopLoading(); web?.destroy() } }
            }
            main.post {
                try {
                    val view = WebView(context)
                    web = view
                    val settings = view.settings
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = false
                    settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.loadsImagesAutomatically = false
                    val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
                    if (!userAgent.isNullOrBlank()) settings.userAgentString = userAgent
                    val collected = LinkedHashSet<String>()
                    fun offer(candidate: String) {
                        if (!isMediaUrl(candidate)) return
                        collected += candidate
                        finish(Sniffed(candidate, headers, settings.userAgentString.orEmpty()))
                    }
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): android.webkit.WebResourceResponse? {
                            request?.url?.toString()?.let(::offer)
                            return null
                        }
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val next = request?.url?.toString().orEmpty()
                            return !next.web()
                        }
                        override fun onPageFinished(view: WebView?, address: String?) {
                            if (done) return
                            val script = "(function(){try{var out=[];" +
                                "document.querySelectorAll('video,source').forEach(function(e){if(e.src)out.push(e.src);if(e.currentSrc)out.push(e.currentSrc)});" +
                                "try{performance.getEntriesByType('resource').forEach(function(e){out.push(e.name)})}catch(_){}" +
                                "return JSON.stringify(out)}catch(_){return '[]'}})()"
                            view?.evaluateJavascript(script) { value ->
                                runCatching {
                                    val text = value?.trim()?.removeSurrounding("\"")?.replace("\\\"", "\"") ?: ""
                                    val array = if (text.startsWith("[")) JSONArray(text) else JSONArray()
                                    for (i in 0 until array.length()) {
                                        val candidate = resolve(address.orEmpty(), array.optString(i))
                                        if (isMediaUrl(candidate)) { offer(candidate); return@evaluateJavascript }
                                    }
                                }
                            }
                            view?.postDelayed({
                                if (!done) {
                                    view.evaluateJavascript("document.documentElement?document.documentElement.innerHTML:''") { html ->
                                        runCatching {
                                            val raw = html?.trim()?.removeSurrounding("\"")?.replace("\\\"", "\"")
                                                ?.replace("\\n", "\n")?.replace("\\/", "/") ?: ""
                                            extractMedia(raw, address.orEmpty())?.let(::offer)
                                        }
                                        if (!done) view.postDelayed({
                                            if (!done) {
                                                view.evaluateJavascript(
                                                    "(function(){try{var es=performance.getEntriesByType('resource');return JSON.stringify(es.map(function(e){return e.name}))}catch(_){return '[]'}})()"
                                                ) { resources ->
                                                    runCatching {
                                                        val raw = resources?.trim()?.removeSurrounding("\"")?.replace("\\\"", "\"") ?: "[]"
                                                        val array = JSONArray(raw)
                                                        for (i in 0 until array.length()) {
                                                            val candidate = resolve(address.orEmpty(), array.optString(i))
                                                            if (isMediaUrl(candidate)) { offer(candidate); return@evaluateJavascript }
                                                        }
                                                    }
                                                    if (!done) finish(null)
                                                }
                                            }
                                        }, 800)
                                    }
                                }
                            }, 1400)
                        }
                    }
                    if (headers.isEmpty()) view.loadUrl(url) else {
                        val map = headers.entries.associateTo(LinkedHashMap()) { it.key to it.value }
                        view.loadUrl(url, map)
                    }
                } catch (_: Throwable) {
                    finish(null)
                }
            }
        }
}
