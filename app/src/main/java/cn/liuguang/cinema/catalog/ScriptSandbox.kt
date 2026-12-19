package cn.liuguang.cinema.catalog

import android.content.Context
import androidx.javascriptengine.*
import cn.liuguang.cinema.data.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Each lookup gets an empty V8 isolate. Neither a DOM, a Java bridge nor an installable
 * package manager is exposed. The only host operation is a bounded public HTTP request. */
internal object ScriptSandbox {
    // AndroidX permits one connected JavaScriptSandbox per application.
    val guard = Mutex()
    private const val MB = 1024 * 1024
    private var connected: JavaScriptSandbox? = null
    private val assetCache = ConcurrentHashMap<String,String>()

    suspend fun query(context: Context,site: Site,bundle: ScriptBundle,request: CatalogRequest,
                      local: JSONObject = JSONObject(), save: (JSONObject) -> Unit = {}): String {
        val ext = if (site.scriptSource?.rules!=null || site.ext==site.scriptSource?.entry) "" else site.ext
        val args = JSONObject().put("op",request.op).put("value",request.value).put("page",request.page)
            .put("filters",JSONObject(request.filters)).put("key",site.key).put("ext",ext ?: "")
            .put("entry",site.scriptSource?.entry?.substringBefore(';').orEmpty()).put("kind",site.scriptSource?.typeName.orEmpty())
        return run(context,site,bundle,args,local,save)
    }

    suspend fun call(context: Context,site: Site,bundle: ScriptBundle,op: String,value: String,flag: String,
                     params: JSONObject,local: JSONObject = JSONObject(),save: (JSONObject) -> Unit = {}): String {
        val ext = if (site.scriptSource?.rules!=null || site.ext==site.scriptSource?.entry) "" else site.ext
        val args = JSONObject().put("op",op).put("value",value).put("page",params.optInt("page",1))
            .put("filters",JSONObject()).put("key",site.key).put("ext",ext ?: "")
            .put("entry",site.scriptSource?.entry?.substringBefore(';').orEmpty()).put("kind",site.scriptSource?.typeName.orEmpty())
            .put("flag",flag).put("id",params.optString("id").ifBlank { value })
            .put("vip",params.optJSONArray("vip") ?: JSONArray())
            .put("url",params.optString("url").ifBlank { value })
            .put("params",params.optJSONObject("params") ?: JSONObject())
        return run(context,site,bundle,args,local,save)
    }

    private suspend fun run(context: Context,site: Site,bundle: ScriptBundle,args: JSONObject,
                            local: JSONObject,save: (JSONObject) -> Unit): String =
        guard.withLock {
            val source = requireNotNull(site.scriptSource)
            val ext = if (source.rules!=null || site.ext==source.entry) "" else site.ext
            args.put("key",site.key).put("ext",ext ?: "").put("entry",source.entry.substringBefore(';'))
                .put("kind",source.typeName).put("local",local)
            if (source.python) args.put("nonces",org.json.JSONArray(List(12) { java.util.UUID.randomUUID().toString() }))
            if (args.toString().toByteArray().size > 192*1024) throw UserProblem("脚本初始化参数过大")
            if (!JavaScriptSandbox.isSupported()) throw UserProblem("此设备没有隔离脚本环境，请更新系统 WebView")
            try {
                evaluate(context.applicationContext,source,bundle,args,save)
            } catch (e: CancellationException) { throw e }
            catch (e: UserProblem) { throw e }
            catch (e: java.io.IOException) { throw e }
            catch (_: java.util.concurrent.TimeoutException) { throw UserProblem("脚本未及时响应，请切换站点") }
            catch (_: Exception) { throw UserProblem("${source.typeName} 目录运行失败，请检查脚本和系统 WebView 版本") }
        }

    private suspend fun evaluate(context:Context,source:ScriptSource,bundle:ScriptBundle,args:JSONObject,
                                 save:(JSONObject)->Unit):String {
        fun resource(path:String) = assetCache.getOrPut(path) {
            context.assets.open(path).bufferedReader().use { it.readText() }
        }
        val box = connected ?: run {
            val connect = JavaScriptSandbox.createConnectedInstanceAsync(context)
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
                }
                evaluate(resource("directory/Directory.js"))
                val input = args.put("main",bundle.entry).put("extra",bundle.rules ?: "")
                evaluate("globalThis.lgStart(JSON.parse(" + JSONObject.quote(input.toString()) + ")); ''")
                var count = 0
                var left = 24*MB
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val state = JSONObject(evaluate("globalThis.lgState()"))
                    state.optJSONObject("local")?.let { next ->
                        if (next.toString().length <= 131072) runCatching { save(next) }
                    }
                    when (state.text("state")) {
                        "wait" -> delay(12)
                        "done" -> return state.text("result").takeIf { it.isNotEmpty() }
                            ?: throw UserProblem("站点没有返回可用目录")
                        "get" -> {
                            if (++count>120 || left<1) throw UserProblem("目录请求过多，请缩小查询范围")
                            val url=state.text("url")
                            if (url.length>8192 || !Net.isPublicEndpoint(url)) throw UserProblem("脚本只能读取公开网站的目录")
                            val headers = state.optJSONObject("headers") ?: JSONObject()
                            val clean = DirectoryWire.safeHeaders(headers, 8192)
                            val method = state.text("method").uppercase().ifEmpty { "GET" }
                            if (method !in setOf("GET","POST","PUT","HEAD","PATCH"))
                                throw UserProblem("脚本只能读取公开网站的目录，不支持目录以外的请求方式")
                            val body = state.text("body").takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
                            if (body != null && body.size > 1024*1024) throw UserProblem("请求内容过大")
                            val response = Net.exchange(url,method,clean,body,limit=minOf(left,8*MB),
                                publicOnly=true,timeoutSeconds=10,allowAnyPort=true)
                            left -= response.bytes.size
                            val responseHeaders = JSONObject()
                            response.headers.names().forEach { name ->
                                response.headers[name]?.let { responseHeaders.put(name.lowercase(), it) }
                            }
                            val reply=JSONObject().put("url",response.url)
                                .put("content",response.catalogText(minOf(8*MB,maxOf(1,response.bytes.size+1))))
                                .put("code",response.code).put("headers",responseHeaders)
                            evaluate("globalThis.lgSupply(JSON.parse(" + JSONObject.quote(reply.toString()) + ")); ''")
                        }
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
