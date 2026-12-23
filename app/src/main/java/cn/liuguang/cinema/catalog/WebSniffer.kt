package cn.liuguang.cinema.catalog

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.SniffRule
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.absolute
import cn.liuguang.cinema.data.hasSiteMarker
import cn.liuguang.cinema.data.web
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import kotlin.coroutines.resume
import kotlin.coroutines.AbstractCoroutineContextElement

/** Result of a bounded, isolated WebView sniff. */
data class Sniffed(val url: String, val headers: Map<String, String> = emptyMap(), val userAgent: String = "")

internal class MediaPageFailure(status: Int) : UserProblem(when (status) {
    401,403 -> "播放页面要求验证或限制了访问（HTTP $status）"
    404,410 -> "播放页面不存在或已失效（HTTP $status）"
    429 -> "播放页面请求过于频繁，请稍后重试（HTTP 429）"
    in 500..599 -> "播放页面暂时不可用，请稍后重试（HTTP $status）"
    else -> "播放页面请求失败（HTTP $status）"
})

/** Optional per-request diagnostics. No global reader, origin, page text or headers. */
internal class WebMediaObserver(val record: (Event,Int) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<WebMediaObserver>
    enum class Event { Start, Request, Blocked, Network, Document, Resource, Finished, Scan, Elements, Frames, Sources, Found, RendererGone, Failed }
}

/** Controlled 12 second headless WebView sniffer for real media URLs and headers. */
object WebSniffer {
    const val DEFAULT_TIMEOUT = 12_000L
    private val mediaPath = Regex(
        """(?i)\.(?:m3u8?|mpd|mp4|m4v|mov|webm|flv|mkv|ts)$|/(?:m3u8|hls|dash|playlist|live)(?:/|$)""")
    private val mediaQuery = Regex(
        """(?i)(?:^|&)(?:format|type|mime)=(?:m3u8|hls|mp4|mpd|flv)(?:&|$)""")
    private val staticFile = Regex(
        """(?i)\.(?:js|css|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|eot|html?|php)(?:[?#]|$)""")
    private val urlPattern = Regex("""https?://[^\s"'<>\\]+""")
    private val protocolRelativePattern = Regex("""(?<=["'])(//[a-zA-Z0-9.-]+/[^\s"'<>\\]+)""")

    fun isMediaUrl(url: String): Boolean = candidate(url.trim(),emptyList(),publicOnly=false,element=false)

    internal fun publicElement(url: String,rules: List<SniffRule>): Boolean =
        candidate(url,rules,publicOnly=true,element=true)

    private fun hostMatches(host: String, pattern: String): Boolean {
        val target = host.lowercase().trimEnd('.')
        val raw = pattern.trim().lowercase().removePrefix("*.").trimStart('.')
        if (raw.isEmpty()) return true
        if (raw.toHttpUrlHost() && target == raw) return true
        return target == raw || target.endsWith(".$raw") || raw == "*"
    }

    private fun String.toHttpUrlHost(): Boolean = startsWith("www.") || contains('.')

    private fun SniffRule.applies(host: String) = hosts.isEmpty() || hosts.any { hostMatches(host,it) }
    private fun List<String>.matchesUrl(url: String) = any { pattern ->
        runCatching { Regex(pattern,RegexOption.IGNORE_CASE).containsMatchIn(url) }.getOrDefault(false)
    }
    private fun excluded(url: String,rules: List<SniffRule>): Boolean {
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
        return rules.any { it.exclude.isNotEmpty() && it.applies(host) && it.exclude.matchesUrl(url) }
    }

    fun matchingRule(url: String,rules: List<SniffRule>): SniffRule? {
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
        return rules.firstOrNull { it.applies(host) && !it.exclude.matchesUrl(url) &&
            (it.regex.isEmpty() || it.regex.matchesUrl(url)) }
    }

    fun shouldSniff(url: String,rules: List<SniffRule>,explicit: Boolean = false): Boolean {
        if (!url.web() || excluded(url,rules)) return false
        return explicit || rules.isEmpty() || matchingRule(url,rules) != null
    }

    private val sourceTag = Regex("""(?i)<(?:video|audio|source)\b[^>]*>""")
    private val sourceAttr = Regex("""(?i)\s(?:src|data-src)\s*=\s*["']([^"']+)["']""")
    private val audioPath = Regex("""(?i)\.(?:mp3|m4a|flac|ogg|aac|opus|wav)$""")
    private val amp = Regex("""(?i)&(?:amp|#0*38|#x0*26);""")

    // A resource request can be an unrelated sound effect. Accept audio only
    // when an actual media element identifies it as a source.
    private fun candidate(address: String,rules: List<SniffRule>,publicOnly: Boolean,element: Boolean): Boolean {
        if (address.length !in 8..16384 || !address.web()) return false
        if (publicOnly && !Net.isPublicEndpoint(address)) return false
        val parsed = runCatching { URI(address) }.getOrNull() ?: return false
        val path = parsed.rawPath.orEmpty()
        val query = parsed.rawQuery.orEmpty()
        if (staticFile.containsMatchIn(path)) return false
        val explicitMedia = mediaPath.containsMatchIn(path) || mediaQuery.containsMatchIn(query) ||
            element && audioPath.containsMatchIn(path)
        if (!explicitMedia) return false
        return !excluded(address,rules)
    }

    fun extractMedia(text: String, base: String = "",rules: List<SniffRule> = emptyList(),
                     publicOnly: Boolean = false): String? {
        val decoded = text.take(524288).replace("\\/", "/").replace("\\u002F", "/", true)
        for (tag in sourceTag.findAll(decoded).take(96)) {
            for (attr in sourceAttr.findAll(tag.value).take(4)) {
                val target = resolve(base,amp.replace(attr.groupValues[1],"&"))
                if (candidate(target,rules,publicOnly,true)) return target
            }
        }
        var first: String? = null
        for (match in urlPattern.findAll(decoded).take(256)) {
            val target = amp.replace(match.value.trimEnd(',', ';', ')', ']', '}', '"', '\''),"&")
            if (!candidate(target,rules,publicOnly,false)) continue
            if (URI(target).rawPath.orEmpty().endsWith(".m3u8",true)) return target
            if (first==null) first=target
        }
        if (base.web()) {
            for (match in protocolRelativePattern.findAll(decoded).take(128)) {
                val target = resolve(base, amp.replace(match.groupValues[1].trimEnd(',', ';', ')', ']', '}'), "&"))
                if (!candidate(target, rules, publicOnly, false)) continue
                if (URI(target).rawPath.orEmpty().endsWith(".m3u8", true)) return target
                if (first == null) first = target
            }
        }
        return first
    }

    // Return arrays directly. WebView already JSON-encodes the result. Avoid
    // hand unescaping a JSON string (which corrupts quotes and query separators).
    private const val FIND_MEDIA = """(function(){
        var sources=[], resources=[], frames=[], budget=196608;
        function add(out, s) {
            if (typeof s==='string' && s.length && s.length<=16384 && budget>=s.length) {
                budget-=s.length; out.push(s);
            }
        }
        var nodes=document.querySelectorAll('video,audio,source');
        for(var i=0;i<Math.min(nodes.length,96);i++) {
            var e=nodes[i]; add(sources,e.currentSrc); add(sources,e.src);
            add(sources,e.getAttribute('data-src'));
        }
        // Only inspect already loaded, visible same-origin players. Never
        // navigate a frame, read a form, recurse or access a foreign window.
        function visible(e) {
            if(!e || !e.getClientRects().length) return false;
            var rect=e.getBoundingClientRect();
            var viewport=e.ownerDocument.defaultView;
            if(rect.width<2 || rect.height<2 || rect.right<=0 || rect.bottom<=0 ||
                (viewport.innerWidth>0 && rect.left>=viewport.innerWidth) ||
                (viewport.innerHeight>0 && rect.top>=viewport.innerHeight)) return false;
            for(var d=0;e && d<16;e=e.parentElement,d++) {
                var css=e.ownerDocument.defaultView.getComputedStyle(e);
                if(e.hidden || e.getAttribute('aria-hidden')==='true' || css.display==='none' ||
                    css.visibility!=='visible' || Number(css.opacity)===0) return false;
            }
            return !e;
        }
        function own(raw,base) {
            if(!raw || raw.length>16384) return '';
            var url=new URL(raw,base);
            if(!/^https?:$/.test(url.protocol) || url.origin!==location.origin || url.username || url.password ||
                /(?:^|[./_-])(?:log[-_]?in|sign[-_]?in|auth|authorize|oauth2?|account|passport|password|captcha|verify|verification|challenge|qrcode|checkout|payment)(?:[./_-]|$)/i.test(decodeURIComponent(url.pathname)) ||
                /(?:[?&])(?:access_token|token|auth|ticket|session|password|cookie|lg_site|client_id|redirect_uri)=/i.test(decodeURIComponent(url.search))) return '';
            return url.href;
        }
        var children=document.querySelectorAll('iframe'),left=96-nodes.length;
        try { if(!own(location.href,document.baseURI)) left=0; } catch(_) { left=0; }
        for(var k=0;k<Math.min(children.length,4) && left>0 && budget>0;k++) try {
            var f=children[k];
            if(f.hasAttribute('sandbox') || f.hasAttribute('srcdoc') || !visible(f)) continue;
            var declared=own(f.getAttribute('src'),document.baseURI);
            if(!declared) continue;
            var child=f.contentDocument;
            if(!child) continue;
            var address=own(child.location.href,document.baseURI);
            if(!address || child.querySelector('form,input[type=password],input[autocomplete=one-time-code]')) continue;
            var media=child.querySelectorAll('video,audio,source'), found=[];
            for(var j=0;j<media.length && left>0 && budget>0;j++,left--) {
                var m=media[j];
                if(!visible(m.tagName==='SOURCE'?m.parentElement:m)) continue;
                var values=[m.currentSrc,m.src,m.getAttribute('data-src')];
                for(var v=0;v<values.length;v++) try { add(found,own(values[v],child.baseURI)); } catch(_) {}
            }
            if(found.length && declared.length+address.length<=budget) {
                frames.push([declared,address,found]);
                budget-=declared.length+address.length;
            }
        } catch(_) {}
        try { performance.getEntriesByType('resource').slice(-150).forEach(function(e){add(resources,e.name)}) } catch (_) {}
        return [sources,resources,nodes.length,children.length,frames];
    })()"""
    private const val PAGE_TEXT = """document.documentElement?document.documentElement.innerHTML.slice(0,524288):''"""

    private suspend fun evaluate(view: WebView,script: String): String? = suspendCancellableCoroutine { reply ->
        view.evaluateJavascript(script) { text -> if (reply.isActive) reply.resume(text) }
    }

    internal fun domMedia(result: String?,base: String,rules: List<SniffRule>,publicOnly: Boolean): String? {
        return parseGroups(result)?.let { domMedia(it,base,rules,publicOnly) }
    }

    private fun parseGroups(result: String?): JSONArray? {
        if (result==null || result.length>1_200_000 || !result.startsWith('[')) return null
        return runCatching { JSONArray(result) }.getOrNull()
    }

    private fun domMedia(groups: JSONArray,base: String,rules: List<SniffRule>,publicOnly: Boolean): String? {
        for (group in 0..1) {
            if (group == 1) groups.optJSONArray(4)?.let { frames ->
                frameMedia(frames,base,rules,publicOnly)?.let { return it }
            }
            val values = groups.optJSONArray(group) ?: continue
            for (i in 0 until minOf(values.length(),if (group==0) 288 else 150)) {
                val value = values.opt(i) as? String ?: continue
                val target = resolve(base,value)
                if (candidate(target,rules,publicOnly,group==0)) return target
            }
        }
        return null
    }

    private val sensitiveFramePath = Regex(
        """(?i)(?:^|[./_-])(?:log[-_]?in|sign[-_]?in|auth|authorize|oauth2?|account|passport|password|captcha|verify|verification|challenge|qrcode|checkout|payment)(?:[./_-]|$)""")
    private val sensitiveFrameParams = setOf("access_token","token","auth","ticket","session","password","cookie",
        "lg_site","client_id","redirect_uri")

    internal fun permittedFrame(origin: HttpUrl,url: String,rules: List<SniffRule>,publicOnly: Boolean): Boolean {
        if (url.length !in 8..16384 || !url.web() || url.hasSiteMarker() ||
            publicOnly && !Net.isPublicEndpoint(url) || excluded(url,rules)) return false
        val address = url.toHttpUrlOrNull() ?: return false
        return origin.scheme == address.scheme && origin.host == address.host && origin.port == address.port &&
            address.pathSegments.none(sensitiveFramePath::containsMatchIn) &&
            address.queryParameterNames.none { it.lowercase() in sensitiveFrameParams }
    }

    private fun frameMedia(frames: JSONArray,base: String,rules: List<SniffRule>,publicOnly: Boolean): String? {
        val origin = base.toHttpUrlOrNull() ?: return null
        fun permitted(url: String) = permittedFrame(origin,url,rules,publicOnly)
        if (!permitted(base)) return null
        var budget = 288
        for (index in 0 until minOf(frames.length(),4)) {
            val frame = frames.optJSONArray(index) ?: continue
            if (frame.length() != 3 || !permitted(frame.optString(0)) || !permitted(frame.optString(1))) continue
            val sources = frame.optJSONArray(2) ?: continue
            for (i in 0 until minOf(sources.length(),budget)) {
                budget--
                val url = sources.opt(i) as? String ?: continue
                if (permitted(url) && candidate(url,rules,publicOnly,true)) return url
            }
        }
        return null
    }

    private suspend fun pageMedia(view: WebView,base: String,rules: List<SniffRule>,publicOnly: Boolean,
                                  loading: Boolean,observer: WebMediaObserver?): String? {
        // This view has no window. View.postDelayed may queue callbacks until
        // attachment. While scripts load, inspect only the requested document's
        // media elements, never the previous page or partial inline scripts.
        val script = if (loading) "location.href===${org.json.JSONObject.quote(base)}?($FIND_MEDIA):null" else FIND_MEDIA
        var playerPending = false
        for (wait in longArrayOf(0L,350L,800L,1400L,2200L)) {
            if (wait==2200L && !playerPending && !loading) break
            delay(wait)
            val result = evaluate(view,script)
            val found = withContext(Dispatchers.Default) {
                val groups = parseGroups(result) ?: return@withContext null
                val elements = groups.optInt(2)
                val frames = groups.optInt(3)
                playerPending = elements>0 || frames>0
                observer?.record?.let { record ->
                    record(WebMediaObserver.Event.Elements,elements)
                    record(WebMediaObserver.Event.Frames,frames)
                    record(WebMediaObserver.Event.Sources,groups.optJSONArray(0)?.length() ?: 0)
                }
                if (loading) groups.put(1,JSONArray())
                domMedia(groups,base,rules,publicOnly)
            }
            if (found != null) return found
            if (!loading && wait == 800L) {
                val html = evaluate(view,PAGE_TEXT) ?: continue
                if (!html.startsWith('"') || html.length>3_200_000) continue
                withContext(Dispatchers.Default) {
                    val text = runCatching { JSONArray("[$html]").getString(0) }.getOrNull()
                    text?.let { extractMedia(it,base,rules,publicOnly) }
                }?.let { return it }
            }
        }
        return null
    }

    private fun resolve(base: String, value: String): String {
        val raw = value.trim()
        if (raw.isBlank() || raw.startsWith("data:", true) || raw.startsWith("blob:", true)) return ""
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        if (raw.startsWith("//")) return "https:$raw"
        if (base.web()) return absolute(base, raw)
        return raw
    }

    private suspend fun fastProbe(url: String, headers: Map<String, String>, publicOnly: Boolean): Sniffed? {
        if (!Net.isPublicEndpoint(url)) return null
        return try {
            val probeHeaders = LinkedHashMap<String, String>().apply {
                putAll(headers)
                if (keys.none { it.equals("Range", true) }) put("Range", "bytes=0-65535")
            }
            val resp = Net.exchange(url, "GET", probeHeaders, null, 65536, publicOnly = publicOnly,
                timeoutSeconds = 3, follow = true, singleAttempt = true, allowAnyPort = true)
            if (resp.code !in 200..299) return null
            val type = resp.headers["Content-Type"].orEmpty().lowercase()
            val head = String(resp.bytes, 0, minOf(resp.bytes.size, 256), Charsets.ISO_8859_1).trimStart()
            val direct = type.startsWith("video/") || type.contains("mpegurl") || type.contains("dash+xml") ||
                head.startsWith("#EXTM3U") || head.startsWith("<MPD", true) || head.contains("<MPD ", true)
            if (!direct) return null
            val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
            Sniffed(resp.url.takeIf(String::web) ?: url, headers, ua)
        } catch (e: CancellationException) { throw e }
        catch (_: Throwable) { null }
    }

    /** Returns null when no WebView/main looper is available (for example JVM tests). */
    suspend fun sniff(context: Context, url: String, headers: Map<String, String> = emptyMap(),
                      rules: List<SniffRule> = emptyList(), timeoutMs: Long = DEFAULT_TIMEOUT,
                      explicit: Boolean = false,publicOnly: Boolean = false): Sniffed? {
        if (!shouldSniff(url,rules,explicit) || publicOnly && !Net.isPublicEndpoint(url)) return null
        if (explicit) {
            fastProbe(url, headers, publicOnly)?.let { return it }
        }
        return try {
            withTimeoutOrNull(timeoutMs.coerceIn(500L, 20_000L)) {
                sniffInternal(context,url,headers,rules,publicOnly)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: MediaPageFailure) { throw e }
        catch (_: Throwable) { null }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun sniffInternal(context: Context,url: String,headers: Map<String,String>,
                                      rules: List<SniffRule>,publicOnly: Boolean): Sniffed? =
        suspendCancellableCoroutine { continuation ->
            val main = Handler(Looper.getMainLooper())
            val observer = continuation.context[WebMediaObserver]
            fun observe(event: WebMediaObserver.Event, value: Int = 1) { observer?.record?.invoke(event,value) }
            observe(WebMediaObserver.Event.Start)
            var web: WebView? = null
            var inspection: Job? = null
            // shouldInterceptRequest runs on a Chromium worker. Keep every
            // WebView access on main, including settings, teardown and callbacks.
            val done = AtomicBoolean()
            fun dispose() {
                main.post {
                    inspection?.cancel()
                    inspection = null
                    val target = web ?: return@post
                    web = null
                    runCatching { target.stopLoading() }
                    runCatching { target.destroy() }
                }
            }
            fun finish(result: Sniffed?, error: MediaPageFailure? = null) {
                if (!done.compareAndSet(false,true)) return
                if (result != null) observe(WebMediaObserver.Event.Found)
                dispose()
                if (!continuation.isActive) return
                if (error == null) continuation.resume(result)
                else continuation.resumeWith(Result.failure(error))
            }
            continuation.invokeOnCancellation {
                if (done.compareAndSet(false,true)) dispose()
            }
            main.post {
                if (done.get() || !continuation.isActive) return@post
                try {
                    val view = WebView(context)
                    web = view
                    val settings = view.settings
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.loadsImagesAutomatically = false
                    val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
                    if (!userAgent.isNullOrBlank()) settings.userAgentString = userAgent
                    val effectiveAgent = settings.userAgentString.orEmpty()
                    fun allowed(candidate: String) = if (publicOnly) Net.isPublicEndpoint(candidate) else candidate.web()
                    fun offer(candidate: String) {
                        if (done.get() || !isMediaUrl(candidate) || !allowed(candidate) || excluded(candidate,rules)) return
                        finish(Sniffed(candidate, headers, effectiveAgent))
                    }
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): android.webkit.WebResourceResponse? {
                            val candidate = request?.url?.toString() ?: return null
                            observe(WebMediaObserver.Event.Request)
                            if (!allowed(candidate)) {
                                observe(WebMediaObserver.Event.Blocked)
                                return android.webkit.WebResourceResponse("text/plain","UTF-8",null)
                            }
                            if (request.method == "GET" && !request.isForMainFrame) offer(candidate)
                            return null
                        }
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val next = request?.url?.toString().orEmpty()
                            return !allowed(next) || excluded(next,rules)
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                            if (request.isForMainFrame) observe(WebMediaObserver.Event.Network,error.errorCode)
                            super.onReceivedError(view,request,error)
                        }
                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: android.webkit.WebResourceResponse) {
                            observe(if (request.isForMainFrame) WebMediaObserver.Event.Document else WebMediaObserver.Event.Resource,
                                errorResponse.statusCode)
                            if (request.isForMainFrame && errorResponse.statusCode in 400..599)
                                finish(null, MediaPageFailure(errorResponse.statusCode))
                        }
                        override fun onPageStarted(view: WebView, address: String?, favicon: android.graphics.Bitmap?) {
                            inspect(view,address,loading=true)
                        }
                        override fun onPageFinished(view: WebView, address: String?) {
                            observe(WebMediaObserver.Event.Finished)
                            inspect(view,address,loading=false)
                        }
                        private fun inspect(view: WebView,address: String?,loading: Boolean) {
                            if (done.get()) return
                            inspection?.cancel()
                            val base = address?.takeIf(::allowed) ?: return finish(null)
                            inspection = CoroutineScope(continuation.context).launch(Dispatchers.Main) {
                                if (loading) delay(350L)
                                if (done.get()) return@launch
                                observe(WebMediaObserver.Event.Scan)
                                val target = try { pageMedia(view,base,rules,publicOnly,loading,observer) }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { observe(WebMediaObserver.Event.Failed); null }
                                if (target!=null || !loading) finish(target?.let { Sniffed(it,headers,effectiveAgent) })
                            }
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                            observe(WebMediaObserver.Event.RendererGone)
                            finish(null)
                            return true
                        }
                    }
                    if (done.get()) return@post
                    if (headers.isEmpty()) view.loadUrl(url) else {
                        val map = headers.entries.associateTo(LinkedHashMap()) { it.key to it.value }
                        view.loadUrl(url, map)
                    }
                } catch (_: Throwable) {
                    observe(WebMediaObserver.Event.Failed)
                    finish(null)
                }
            }
        }
}
