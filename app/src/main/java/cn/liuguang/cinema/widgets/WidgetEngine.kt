package cn.liuguang.cinema.widgets

import cn.liuguang.cinema.BuildConfig
import android.content.Context
import androidx.javascriptengine.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class WidgetParam(val name: String, val title: String, val extras: List<Choice>, val default: String,
                       val type: String, val parent: String, val accepted: List<String>) {
    fun visible(data: Map<String,String>) = parent.isBlank() || data[parent] in accepted
}
data class Module(val id: String, val title: String, val function: String, val type: String, val fields: List<WidgetParam>) {
    fun form(input: Map<String,String>, board: Boolean): Map<String,String> {
        val resolved = linkedMapOf<String,String>()
        repeat(fields.size) {
            for (field in fields) {
                if (field.name in resolved || !field.visible(resolved)) continue
                val raw = input[field.name] ?: field.default
                val value = when {
                    field.type == "constant" -> field.default
                    field.extras.isNotEmpty() -> raw.takeIf { v -> field.extras.any { it.value == v } } ?: field.default
                    board -> field.default
                    else -> raw.take(2048)
                }
                resolved[field.name] = value
            }
        }
        return resolved
    }
}
data class Widget(val id: String, val name: String, val version: String, val summary: String, val author: String,
                  val source: String, val digest: String, val modules: List<Module>, val raw: String, val meta: JSONObject) {
    fun json() = JSONObject().put("source",source).put("digest",digest).put("script",raw).put("meta",meta)
}
data class WidgetRow(val film: Film, val next: String = "",val params: Map<String,String> = emptyMap(),val category: Boolean = false)
data class Subscription(val id: String,val name: String,val address: String,val expected: String)

object WidgetEngine {
    val featured = listOf("calendar" to "番剧日历","series" to "环球剧集","film" to "光影年表",
        "double" to "双片联映","sound" to "声音放映室","city" to "银幕漫游")
    private val safeId = Regex("[a-zA-Z0-9_.:-]{1,128}")
    private val identifier = Regex("""[A-Za-z_][\w]*(?:\.[A-Za-z_][\w]*){0,3}""")
    private val version = Regex("""[0-9]{1,8}(?:\.[0-9]{1,8}){0,3}""")
    private val guard = cn.liuguang.cinema.catalog.ScriptSandbox.guard
    private val memories = java.util.concurrent.ConcurrentHashMap<String,String>()
    private fun label(raw: Any?): String = if (raw is JSONObject)
        listOf("zh-CN","zh-Hans","zh","default","en").firstNotNullOfOrNull { raw.text(it).takeIf(String::isNotBlank) }.orEmpty()
        else raw?.toString()?.takeUnless { it == "null" }.orEmpty().trim()
    private fun field(o: JSONObject): WidgetParam? {
        val name = o.text("name")
        if (!safeId.matches(name)) return null
        val type = o.text("type","input")
        val values = o.optJSONArray("enumOptions") ?: o.optJSONArray("enumValues") ?: JSONArray()
        val choices = (0 until minOf(200,values.length())).map { i ->
            val obj = values.optJSONObject(i)
            val v = obj?.text("value") ?: values.optString(i)
            Choice(label(obj?.opt("title") ?: obj?.opt("label")).ifBlank { v },v)
        }
        val rule = o.optJSONObject("belongTo") ?: o.objects("belongTo").firstOrNull()
        val parent = rule?.text("paramName").orEmpty()
        val allowed = rule?.optJSONArray("value")?.strings() ?: listOfNotNull(rule?.text("value"))
        val default = o.text("defaultValue").ifEmpty { o.text("value") }.ifEmpty { choices.firstOrNull()?.value.orEmpty() }
        return WidgetParam(name,label(o.opt("label")).ifEmpty { name },choices,default,type,parent,allowed)
    }
    fun parse(info: JSONObject, code: String, source: String): Widget {
        val id = info.text("id")
        val title = label(info.opt("title")).ifBlank { label(info.opt("name")) }
        if (!safeId.matches(id) || title.isBlank() || !version.matches(info.text("version"))) throw UserProblem("请核对组件 ID、名称与数字版本")
        val definitions = info.objects("modules").toMutableList()
        info.optJSONObject("search")?.let { definitions.add(JSONObject(it.toString()).put("type","search")) }
        val modules = definitions.take(64).mapNotNull { o ->
            val fn = o.text("functionName")
            if (!identifier.matches(fn) || fn.split('.').any { it in setOf("constructor","prototype","__proto__") }) return@mapNotNull null
            val moduleId = o.text("id").ifBlank { fn }
            if (!safeId.matches(moduleId)) return@mapNotNull null
            val fields = (info.objects("globalParams") + o.objects("params")).mapNotNull(::field).associateBy { it.name }.values.take(32).toMutableList()
            val type = o.text("type","media_list")
            if (type == "search" && fields.none { it.name == "keyword" })
                fields.add(WidgetParam("keyword","关键词",emptyList(),"","string","",emptyList()))
            Module(moduleId,label(o.opt("title")).ifBlank { fn },fn,type,fields)
        }.distinctBy { it.id }
        if (modules.isEmpty()) throw UserProblem("没有可用的片单、分类或搜索模块")
        return Widget(id,title.take(120),info.text("version"),label(info.opt("description")).take(1000),
            label(info.opt("author")).take(120),source,code.sha256(),modules,code,info)
    }
    fun installed(store: Vault): List<Widget> = store.array("widgets").objects().map { row ->
        val code = row.text("script") // Preserve script bytes for digest comparison below.
        val exact = row.optString("script",code)
        if (row.text("digest") != exact.sha256()) throw UserProblem("组件摘要不匹配，请移除后重新安装")
        parse(row.getJSONObject("meta"),exact,row.text("source"))
    }
    fun install(store: Vault, widget: Widget) {
        val current = installed(store)
        val old = current.firstOrNull { it.id == widget.id }
        if (old != null) {
            if (old.source != widget.source) throw UserProblem("标识相同但来源不同，请先核实并移除旧版")
            if (!newer(widget.version,old.version)) throw UserProblem("版本没有提高，保留已安装内容")
            memories.remove(old.digest)
        }
        if (current.size >= 64 && old == null) throw UserProblem("最多安装 64 个组件")
        store.put("widgets",JSONArray((listOf(widget) + current.filterNot { it.id == widget.id }).map { it.json() }))
    }
    fun remove(store: Vault, widget: Widget) {
        store.put("widgets",JSONArray(installed(store).filterNot { it.id == widget.id }.map { it.json() }))
        memories.remove(widget.digest)
    }
    fun newer(incoming: String, previous: String): Boolean {
        fun parts(v: String) = v.split('.').map { it.toInt() } + List(4) { 0 }
        val a = parts(incoming); val b = parts(previous)
        for (i in 0..3) if (a[i] != b[i]) return a[i] > b[i]
        return false
    }
    fun subscriptions(raw: String): List<Subscription> {
        val rows = if (raw.trimStart().startsWith("[")) JSONArray(raw).objects() else JSONObject(raw).objects("widgets")
        return rows.take(64).mapNotNull {
            val url = it.text("url")
            if (!valid(url)) return@mapNotNull null
            Subscription(it.text("id"), it.text("title").ifBlank { url.label() },url,it.text("sha256"))
        }.ifEmpty { throw UserProblem("订阅中没有符合要求的 HTTPS 脚本") }
    }
    fun valid(address: String): Boolean = runCatching {
        val u = address.toHttpUrl()
        address.web() && u.isHttps && u.port == 443 && u.query == null && u.fragment == null
    }.getOrDefault(false)
    suspend fun remote(address: String): String {
        if (!valid(address)) throw UserProblem("组件来源需要无查询参数和片段的标准 HTTPS 地址")
        return Net.read(address,limit = 524288,publicOnly = true,subscription = true).text()
    }
    suspend fun preview(context: Context, content: String, origin: String, subscription: Subscription? = null): Widget {
        val code = content.removePrefix("\uFEFF")
        if (subscription != null && subscription.expected.isNotEmpty() && !code.sha256().equals(subscription.expected,true))
            throw UserProblem("组件校验值与订阅清单不一致")
        val meta = evaluate(context,code,null,emptyMap())
        val result = parse(meta,code,origin)
        if (subscription != null && subscription.id.isNotBlank() && subscription.id != result.id) throw UserProblem("组件 ID 与清单不一致")
        return result
    }
    suspend fun run(context: Context, widget: Widget, module: Module, values: Map<String,String>): List<WidgetRow> {
        if (widget.modules.none { it == module }) throw UserProblem("找不到已声明的模块")
        val result = evaluate(context,widget.raw,module,values)
        return result.objects("items").take(150).mapNotNull { row ->
            val title = label(row.opt("title")).ifBlank { label(row.opt("name")) }.take(256)
            if (title.isBlank()) return@mapNotNull null
            var picture = listOf("posterUrl","posterPath","poster","cover","icon").firstNotNullOfOrNull { row.text(it).takeIf(String::isNotBlank) }.orEmpty()
            if (picture.startsWith("/") && !picture.startsWith("//")) picture = "https://image.tmdb.org/t/p/w500$picture"
            if (!picture.startsWith("https://") || !picture.web()) picture = ""
            val film = Film("widget", row.text("id").ifBlank { title },title,picture,remark = row.text("subTitle").take(90),
                score = row.text("rating").take(8), year = row.text("releaseDate").ifBlank { row.text("year") }.take(4),
                description = row.text("description").take(1024))
            val params = row.optJSONObject("params") ?: JSONObject()
            val input = params.keys().asSequence().take(32).filter { params.opt(it).let { v -> v is String || v is Number || v is Boolean } }
                .associateWith { params.text(it).take(256) }
            WidgetRow(film,row.text("moduleId"),input,module.type == "category")
        }
    }
    private suspend fun evaluate(context: Context, code: String, module: Module?, values: Map<String,String>): JSONObject = guard.withLock {
        if (code.toByteArray().size !in 1..524288) throw UserProblem("脚本应为 512 KB 以内的 UTF-8 明文")
        withContext(Dispatchers.IO) {
            if (!JavaScriptSandbox.isSupported()) throw UserProblem("此设备暂无隔离脚本环境，请更新系统 WebView")
            val key = code.sha256()
            val bridge = context.assets.open("WidgetBridge.js").bufferedReader().use { it.readText() }
            try {
                withTimeoutOrNull(if (module == null) 10000L else 45000L) {
                    val sandbox = JavaScriptSandbox.createConnectedInstanceAsync(context.applicationContext).get(6,TimeUnit.SECONDS)
                    sandbox.use { box ->
                        val params = IsolateStartupParameters()
                        if (!box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION))
                            throw UserProblem("请更新系统 WebView 后再使用组件")
                        if (box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE))
                            params.setMaxHeapSizeBytes(40L * 1024 * 1024)
                        else throw UserProblem("系统 WebView 不支持限制组件内存，请更新后再试")
                        if (box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT))
                            params.setMaxEvaluationReturnSizeBytes(2 * 1024 * 1024)
                        else throw UserProblem("系统 WebView 不支持限制组件结果，请更新后再试")
                        box.createIsolate(params).use { isolate ->
                            suspend fun js(source: String): String = runInterruptible {
                                isolate.evaluateJavaScriptAsync(source).get(3,TimeUnit.SECONDS)
                            }
                            val metadata = js(bridge + "\n" + code + "\n;JSON.stringify({info:WidgetMetadata,pending:__nextId});")
                            val parsed = JSONObject(metadata)
                            if (parsed.optInt("pending") > 0) throw UserProblem("组件在预览期间请求网络，已拒绝")
                            if (module == null) return@withTimeoutOrNull parsed.getJSONObject("info")
                            val fn = module.function
                            val form = JSONObject(values)
                            module.fields.forEach { p ->
                                val value = values[p.name] ?: return@forEach
                                if (p.type == "number" || p.name in setOf("page","count","offset")) form.put(p.name,value.toDoubleOrNull() ?: 0)
                                if (p.type == "boolean") form.put(p.name,value.toBoolean())
                            }
                            val memory = JSONObject.quote(memories[key] ?: "{}")
                            js("__invoke(typeof $fn === 'function' ? $fn : module.exports.$fn, JSON.parse(${JSONObject.quote(form.toString())}), JSON.parse($memory))")
                            var count = 0
                            while (isActive) {
                                val out = JSONObject(js("__read()"))
                                if (out.text("state") == "failed") throw UserProblem("组件运行失败，请核对输入和数据源")
                                if (out.text("state") == "ready") {
                                    val state = out.optJSONObject("memory") ?: JSONObject()
                                    if (state.length() <= 128 && state.toString().length <= 32768) memories[key] = state.toString()
                                    return@withTimeoutOrNull out
                                }
                                val requests = out.objects("requests")
                                if (requests.isEmpty()) delay(30)
                                for (r in requests) {
                                    if (++count > 12) throw UserProblem("单次组件请求超出 12 条")
                                    val body = query(r)
                                    js("__reply(${r.getInt("id")},${JSONObject.quote(body)},${r.optBoolean("decodable",true)})")
                                }
                            }
                            throw CancellationException()
                        }
                    }
                } ?: throw UserProblem("组件运行超时")
            } catch (ex: TimeoutException) { throw UserProblem("脚本执行超时") }
            catch (ex: java.util.concurrent.ExecutionException) { throw UserProblem("无法在隔离环境中执行这个组件") }
        }
    }
    private suspend fun query(row: JSONObject): String {
        val method = row.text("method")
        val address = row.text("url")
        if (!address.web() || method !in listOf("POST","GET") || address.length > 8192) throw UserProblem("组件请求地址或方法无效")
        val headers = mutableMapOf("User-Agent" to "LiuguangCinema/${BuildConfig.VERSION_NAME} (https://github.com/binchen6/Liuguang-Cinema-Android)")
        row.optJSONObject("headers")?.let { fields ->
            fields.keys().forEach { if (it.lowercase() in listOf("accept","accept-language","referer","user-agent")) headers[it] = fields.text(it).take(512) }
        }
        val url = address.toHttpUrl().newBuilder()
        row.optJSONObject("params")?.let { fields -> fields.keys().asSequence().take(50).forEach { url.addQueryParameter(it,fields.text(it).take(1024)) } }
        val body = if (method == "POST") row.text("data").take(65536).toRequestBody("application/json".toMediaType()) else null
        return Net.read(url.build().toString(),headers,2097152,true,method,body).text()
    }
}
