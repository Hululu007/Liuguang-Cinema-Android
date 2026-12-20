package cn.liuguang.cinema.catalog

import android.content.Context
import androidx.javascriptengine.*
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Each lookup gets an empty V8 isolate. Neither a DOM, a Java bridge nor an installable
 * package manager is exposed. Public HTTP is bounded. Only a matching local
 * gesture can supply a host-projected account status or public search. */
internal object ScriptSandbox {
    // AndroidX permits one connected JavaScriptSandbox per application.
    val guard = Mutex()
    private const val MB = 1024 * 1024
    private var connected: JavaScriptSandbox? = null
    private val assetCache = ConcurrentHashMap<String,String>()

    suspend fun query(context: Context,site: Site,bundle: ScriptBundle,request: CatalogRequest,
                      state: DirectoryScriptState? = null, access: ScriptAccess? = null): String {
        val ext = if (site.scriptSource?.rules!=null || site.ext==site.scriptSource?.entry) "" else site.ext
        val args = JSONObject().put("op",request.op).put("value",request.value).put("page",request.page)
            .put("filters",JSONObject(request.filters)).put("key",site.key).put("ext",ext ?: "")
            .put("entry",site.scriptSource?.entry?.substringBefore(';').orEmpty()).put("kind",site.scriptSource?.typeName.orEmpty())
        return run(context,site,bundle,args,state,access)
    }

    suspend fun call(context: Context,site: Site,bundle: ScriptBundle,op: String,value: String,flag: String,
                     params: JSONObject,state: DirectoryScriptState? = null,access: ScriptAccess? = null,
                     payload: ((ByteArray) -> Unit)? = null): String {
        val ext = if (site.scriptSource?.rules!=null || site.ext==site.scriptSource?.entry) "" else site.ext
        val args = JSONObject().put("op",op).put("value",value).put("page",params.optInt("page",1))
            .put("filters",JSONObject()).put("key",site.key).put("ext",ext ?: "")
            .put("entry",site.scriptSource?.entry?.substringBefore(';').orEmpty()).put("kind",site.scriptSource?.typeName.orEmpty())
            .put("flag",flag).put("id",params.optString("id").ifBlank { value })
            .put("vip",params.optJSONArray("vip") ?: JSONArray())
            .put("url",params.optString("url").ifBlank { value })
            .put("params",params.optJSONObject("params") ?: JSONObject())
        val page = if (op == "player") currentCoroutineContext()[UzPlayerPage]?.takeIf {
            it.accepts(site,bundle.uzHome)
        } else null
        if (page != null) args.put("_uzPage",true)
        val result = run(context,site,bundle,args,state,access,payload)
        // Resolve only after the isolate and its shared service lock are released.
        return page?.resolve(site,bundle.uzHome,result) ?: result
    }

    private suspend fun run(context: Context,site: Site,bundle: ScriptBundle,args: JSONObject,
                            state: DirectoryScriptState?,access: ScriptAccess?,payload: ((ByteArray) -> Unit)? = null): String =
        guard.withLock {
            val local = state?.read() ?: JSONObject()
            val source = requireNotNull(site.scriptSource)
            val ext = if (source.rules!=null || site.ext==source.entry) "" else site.ext
            val once = DirectorySubmission.once(args.optString("op"),currentCoroutineContext()[DirectoryGesture] != null)
            args.put("key",site.key).put("ext",ext ?: "").put("entry",source.entry.substringBefore(';'))
                .put("kind",source.typeName).put("local",local).put("_singleAttempt",once)
                .put("_binaryProxy",payload != null && args.optString("op") == "proxy")
            source.uzVideo?.let { uz ->
                if (args.optString("op") !in setOf("home","category","search","detail","player"))
                    throw UserProblem("此 UZ 视频扩展未提供这项操作")
                // Never pass the subscription URL, script address, arbitrary
                // extension data or environment to a UZ guest.
                args.put("entry","").put("ext","").put("uzVideo",uz.type).put("uzHome",bundle.uzHome)
                    .put("uzBinding",bundle.uzBinding)
                if (BuildConfig.DEBUG) args.put("_uzDiagnostic",true)
            }
            if (source.python) args.put("nonces",org.json.JSONArray(List(12) { java.util.UUID.randomUUID().toString() }))
            if (args.toString().toByteArray().size > 192*1024) throw UserProblem("脚本初始化参数过大")
            if (!JavaScriptSandbox.isSupported()) throw UserProblem("此设备没有隔离脚本环境，请更新系统 WebView")
            try {
                access?.checkActive()
                evaluate(context.applicationContext,source,bundle,args,payload,access) { next ->
                    // Account-derived status cannot enter a reusable script namespace.
                    if (access?.used != true) state?.save(next)
                    else if (once && (local.length() != next.length() ||
                        next.keys().asSequence().any { local.opt(it) != next.opt(it) }))
                        throw ScriptSettingsNotSaved()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: UserProblem) { throw e }
            catch (e: java.io.IOException) { throw e }
            catch (_: java.util.concurrent.TimeoutException) { throw UserProblem("脚本未及时响应，请切换站点") }
            catch (_: Exception) { throw UserProblem("${source.typeName} 目录运行失败，请检查脚本和系统 WebView 版本") }
        }

    /** Stay under the isolate's 2 MiB return limit without allowing an
     * unbounded allocation or re-running a proxy callback. */
    internal suspend fun proxyBody(size: Int, read: suspend (Int,Int) -> String): ByteArray {
        fun invalid(): Nothing = throw UserProblem("脚本代理分片超出限制或长度有误")
        if (size !in 1..8*MB) invalid()
        val data = ByteArray(size)
        val decoder = java.util.Base64.getDecoder()
        var offset = 0
        while (offset < size) {
            currentCoroutineContext().ensureActive()
            val length = minOf(384*1024,size-offset)
            val encoded = read(offset,length)
            if (encoded.length !in length*4/3..((length+2)/3)*4) invalid()
            val bytes = try { decoder.decode(encoded) } catch (_: IllegalArgumentException) { invalid() }
            if (bytes.size != length) invalid()
            bytes.copyInto(data,offset)
            offset += length
        }
        return data
    }

    private suspend fun evaluate(context:Context,source:ScriptSource,bundle:ScriptBundle,args:JSONObject,
                                 payload: ((ByteArray) -> Unit)?, access: ScriptAccess?,
                                 save:suspend (JSONObject)->Unit):String {
        fun resource(path:String) = assetCache.getOrPut(path) {
            context.assets.open(path).bufferedReader().use { it.readText() }
        }
        val box = connected ?: run {
            // The shared service may outlive a dialog or a repository-specific context.
            val connect = JavaScriptSandbox.createConnectedInstanceAsync(context.applicationContext ?: context)
            val fresh = try { runInterruptible { connect.get(6,TimeUnit.SECONDS) } }
                catch (e: Exception) { connect.cancel(true); throw e }
            connected = fresh
            fresh
        }
        try {
            fun unsupported(): Nothing = throw UserProblem("请更新系统 WebView 以支持隔离目录")
            if (!box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION)) unsupported()
            val params = IsolateStartupParameters()
            if (box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) {
                params.setMaxHeapSizeBytes(if (source.python) 64L*MB else 40L*MB)
            } else unsupported()
            if (box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
                params.setMaxEvaluationReturnSizeBytes(2*MB)
            } else unsupported()
            box.createIsolate(params).use { isolate ->
                suspend fun evaluate(code: String): String {
                    currentCoroutineContext().ensureActive()
                    return runInterruptible { isolate.evaluateJavaScriptAsync(code).get(4,TimeUnit.SECONDS) }
                }
                if (source.python) {
                    evaluate("globalThis.window=globalThis;globalThis.self=globalThis;\n" +
                        resource("skulpt/skulpt.min.js") + "\n" + resource("skulpt/skulpt-stdlib.js") + "\n;''")
                    evaluate(resource("directory/Modules.js"))
                    evaluate(resource("directory/Python.js"))
                } else {
                    evaluate(resource("directory/Selectors.js"))
                    evaluate(resource("directory/Modules.js"))
                    evaluate(resource("directory/Rules.js"))
                    if (source.uz) {
                        evaluate(resource("directory/UzSelectors.js"))
                        evaluate(resource("directory/UzVideo.js"))
                    }
                }
                evaluate(resource("directory/Directory.js"))
                val input = args.put("main",bundle.entry).put("extra",bundle.rules ?: "")
                evaluate("globalThis.lgStart(JSON.parse(" + JSONObject.quote(input.toString()) + ")); ''")
                var count = 0
                var left = 24*MB
                var lastHttp = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val state = JSONObject(evaluate("globalThis.lgState()"))
                    val operation = state.text("state")
                    if (source.uz && operation != "wait" && operation != "get" && operation != "done")
                        throw UzVideoIssue.problem(state,lastHttp,BuildConfig.DEBUG)
                    when (operation) {
                        "wait" -> delay(12)
                        "done" -> {
                            val result = if (args.optString("op") == "action")
                                DirectoryDetailResult.action(state.text("result"),false,"")
                            else state.text("result").takeIf { it.isNotEmpty() }
                                ?: throw UserProblem("站点没有返回可用目录")
                            val binary = if (!state.has("proxyBytes")) null else {
                                if (payload == null || args.optString("op") != "proxy" ||
                                    result.toByteArray().size > DirectoryProxyFrame.MAX_HEADER)
                                    throw UserProblem("脚本代理返回了无效数据")
                                val header = JSONObject(result)
                                if (header.opt("base64") != true || header.opt("body") != "")
                                    throw UserProblem("脚本代理返回了无效数据")
                                proxyBody(state.optInt("proxyBytes")) { offset,length ->
                                    evaluate("globalThis.lgProxyPart($offset,$length)")
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            access?.checkActive()
                            state.optJSONObject("local")?.let { save(it) }
                            currentCoroutineContext().ensureActive()
                            if (binary != null) payload?.invoke(binary)
                            return result
                        }
                        "get" -> {
                            if (++count>120 || left<1) throw UserProblem("目录请求过多，请缩小查询范围")
                            val url=state.text("url")
                            if (url.length>8192 || !Net.isPublicEndpoint(url)) throw UserProblem("脚本只能读取公开网站的目录")
                            val headers = state.optJSONObject("headers") ?: JSONObject()
                            val clean = DirectoryWire.safeHeaders(headers, 8192)
                            val method = state.text("method").uppercase().ifEmpty { "GET" }
                            if (method !in setOf("GET","POST","PUT","HEAD","PATCH") ||
                                source.uz && method !in setOf("GET","HEAD","POST"))
                                throw UserProblem("脚本只能读取公开网站的目录，不支持目录以外的请求方式")
                            val body = state.optString("body").takeIf { it.isNotEmpty() }?.let {
                                if (state.optBoolean("binary")) java.util.Base64.getDecoder().decode(it)
                                else it.toByteArray(Charsets.UTF_8)
                            }
                            if (body != null && body.size > 1024*1024) throw UserProblem("请求内容过大")
                            val buffer = state.optInt("buffer")
                            val action = args.optBoolean("_singleAttempt")
                            if (access?.used == true) access.checkActive()
                            val response = access?.reply(url,method,state.optJSONObject("headers"),body,buffer)
                                ?: Net.exchange(url,method,clean,body,limit=minOf(left,8*MB),
                                publicOnly=true,timeoutSeconds=10,allowAnyPort=true,
                                follow=!action && state.optBoolean("follow",true),
                                singleAttempt=action || method !in setOf("GET","HEAD"))
                            if (response.bytes.size > left) throw UserProblem("目录请求过多，请缩小查询范围")
                            lastHttp = response.code
                            left -= response.bytes.size
                            val responseHeaders = JSONObject()
                            response.headers.names().forEach { name ->
                                response.headers[name]?.let { responseHeaders.put(name.lowercase(), it) }
                            }
                            val content = if (buffer in 1..2) java.util.Base64.getEncoder().encodeToString(response.bytes)
                                else response.catalogText(minOf(8*MB,maxOf(1,response.bytes.size+1)))
                            val reply=JSONObject().put("url",response.url)
                                .put("content",content)
                                .put("code",response.code).put("headers",responseHeaders)
                            if (access?.used == true) access.checkActive()
                            evaluate("globalThis.lgSupply(JSON.parse(" + JSONObject.quote(reply.toString()) + ")); ''")
                        }
                        "changed" -> throw UserProblem("脚本重复提交时参数已变化，已停止重发，请先核对原站状态")
                        "module" -> throw UserProblem("此${source.typeName}站点需要额外的脚本模块")
                        "method" -> throw UserProblem("此站点要求目录以外的访问方式，请使用其他片源")
                        "missing" -> throw UserProblem("此脚本未提供该目录操作")
                        "rule" -> throw UserProblem("此站点使用未支持的网页规则，请切换站点")
                        "syntax" -> throw UserProblem("${source.typeName} 脚本格式或语言版本不兼容")
                        "reference" -> throw UserProblem("${source.typeName} 脚本依赖的函数或变量不可用")
                        "type" -> throw UserProblem("${source.typeName} 脚本读取到的数据格式不匹配")
                        "range" -> throw UserProblem("${source.typeName} 脚本超出可处理范围")
                        else -> throw UserProblem("${source.typeName} 站点未能读取此目录")
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: UserProblem) { throw e }
        catch (e: Exception) {
            if (connected === box) connected = null
            runCatching { box.close() }
            throw e
        }
    }
}
