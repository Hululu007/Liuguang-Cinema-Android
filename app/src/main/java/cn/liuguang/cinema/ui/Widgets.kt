package cn.liuguang.cinema.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.widgets.*
import kotlinx.coroutines.*

@Composable fun Widgets(model: CinemaModel) {
    val store = model.store
    val context = LocalContext.current
    val layout = LocalLayout.current
    val scope = rememberCoroutineScope()
    var library by remember { mutableStateOf(WidgetEngine.installed(store)) }
    var active by rememberSaveable { mutableStateOf(store.string("preferredWidget")) }
    var tab by rememberSaveable { mutableIntStateOf(if (library.isNotEmpty()) 1 else 0) }
    var moduleId by rememberSaveable { mutableStateOf("") }
    val current = library.firstOrNull { it.id == active } ?: library.firstOrNull()
    val module = current?.modules?.find { it.id == moduleId } ?: current?.modules?.firstOrNull()
    var selected by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
    var preview by remember { mutableStateOf<Widget?>(null) }
    var address by remember { mutableStateOf("") }
    var sources by remember { mutableStateOf<List<Subscription>>(emptyList()) }
    var drop by remember { mutableStateOf<Widget?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    var rows by remember { mutableStateOf<List<WidgetRow>>(emptyList()) }
    var choose by remember { mutableStateOf<WidgetRow?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var last by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun cancel() { work?.cancel(); work = null }
    fun reset() { cancel(); rows = emptyList(); selected = emptyMap(); error = ""; last = false; page = 0 }
    fun perform(block: suspend () -> Unit) {
        cancel()
        work = scope.launch {
            error = ""
            try { block() }
            catch (ex: Exception) { if (ex !is CancellationException) { error = ex.forUser(); model.alert(error) } }
            finally { if (isActive) work = null }
        }
    }
    suspend fun examine(text: String, source: String, entry: Subscription? = null, updating: Widget? = null) {
        if (text.trimStart().let { it.startsWith("{") || it.startsWith("[") } && entry == null && updating == null) {
            sources = WidgetEngine.subscriptions(text)
        } else {
            val widget = WidgetEngine.preview(context,text,source,entry)
            if (updating != null && (widget.id != updating.id || !WidgetEngine.newer(widget.version,updating.version)))
                throw UserProblem("没有发现标识一致的更新版本")
            preview = widget
        }
    }
    val local = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) perform {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { String(it.bounded(524288),Charsets.UTF_8) } ?: throw UserProblem("无法读取文件")
            }
            examine(text.removePrefix("\uFEFF"),"local")
        }
    }
    fun load(currentWidget: Widget, next: Module, params: Map<String,String>, number: Int = 1) = perform {
        val fields = next.form(params,false).toMutableMap()
        if (next.type == "search" && fields["keyword"].isNullOrBlank()) throw UserProblem("请先输入关键词")
        if ("page" in fields) fields["page"] = number.toString()
        if ("offset" in fields) fields["offset"] = ((number - 1) * 20).toString()
        if ("count" in fields) fields["count"] = "20"
        val batch = WidgetEngine.run(context,currentWidget,next,fields)
        currentCoroutineContext().ensureActive()
        val merged = (if (number == 1) batch else rows + batch).distinctBy { it.film.identity to it.film.name }
        last = batch.isEmpty() || number > 1 && merged.size <= rows.size
        page = number
        rows = merged
        if (rows.isEmpty()) error = "当前条件下没有内容。"
    }
    Column(Modifier.fillMaxSize()) {
        Head("组件", { model.back() })
        Column(Modifier.padding(horizontal = layout.edge)) {
            Tags(listOf("流光精选","已安装","导入组件"),tab) {
                tab = it; reset()
            }
            if (work != null) Row(verticalAlignment = Alignment.CenterVertically) {
                LinearProgressIndicator(Modifier.weight(1f))
                TextButton({ cancel() }) { Text("取消") }
            }
            if (error.isNotEmpty()) Text(error,style = typography.bodyMedium,color = palette.error)
            val list = key(tab,current?.id,module?.id) { rememberLazyListState() }
            val feed = rememberFeed(list)
            Box(Modifier.weight(1f)) {
                LazyColumn(Modifier.fillMaxSize().then(feed.input),list,verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top=12.dp,bottom=feed.bottomInset(12.dp))) {
                    when (tab) {
                        0 -> {
                            item { Text("预览来源与模块后，再决定是否安装。精选组件不提供影片播放地址。", color = palette.onSurfaceVariant) }
                            itemsIndexed(WidgetEngine.featured) { i,(name,title) ->
                                Panel {
                                    Entry(title, when (name) {
                                        "calendar" -> "Bangumi · 每周放送、口碑和搜索"
                                        "series" -> "TVmaze · 原名查剧和分区节目表"
                                        else -> "内置片单 · 可离线浏览"
                                    },listOf(Icons.Outlined.CalendarToday,Icons.Outlined.Public,Icons.Outlined.Movie,Icons.Outlined.Theaters,Icons.Outlined.Headphones,Icons.Outlined.LocationCity)[i]) {
                                        perform {
                                            val script = context.assets.open("widgets/$name.js").bufferedReader().use { it.readText() }
                                            examine(script,"builtin:$name")
                                        }
                                    }
                                }
                            }
                        }
                        1 -> {
                            if (current == null || module == null) item { Hint("暂无已安装组件。","浏览精选") { tab = 0 } }
                            else {
                                item {
                                    Tags(library.map { it.name },library.indexOf(current)) {
                                        reset(); active = library[it].id; moduleId = ""
                                    }
                                    Text(current.summary,style = typography.bodySmall)
                                    Buttons {
                                        Action("设为首选",Icons.Outlined.PushPin) { store.put("preferredWidget",current.id); model.alert("已设为首选") }
                                        if (WidgetEngine.valid(current.source)) Action("检查更新") { perform {
                                            examine(WidgetEngine.remote(current.source),current.source,updating = current)
                                        } }
                                        Action("移除",Icons.Outlined.DeleteOutline) { drop = current }
                                    }
                                    Section("数据源")
                                    Tags(current.modules.map { it.title }, current.modules.indexOf(module)) {
                                        reset(); moduleId = current.modules[it].id
                                    }
                                    WidgetFields(module,selected,false) { values ->
                                        selected = values; rows = emptyList(); page = 0; cancel()
                                    }
                                    Action("加载片单",Icons.Outlined.PlayArrow,true,work == null) { load(current,module,selected) }
                                }
                                items(rows) { row ->
                                    Entry(row.film.name,row.film.subtitle,if (row.category) Icons.Outlined.Folder else Icons.Outlined.Movie) {
                                        if (row.category) choose = row else model.searchFor(row.film.name,"")
                                    }
                                }
                            }
                        }
                        else -> {
                            item {
                                Text("支持明文 WidgetMetadata 脚本或 .fwd 订阅清单。脚本可向公共网络发送你填写的参数，切勿输入个人凭据。")
                                Field("公开 HTTPS 地址",address,paste = true) { address = it }
                                Buttons {
                                    Action("预览链接",Icons.Outlined.Link,true,work == null && WidgetEngine.valid(address.trim())) {
                                        val link = address.trim()
                                        perform { examine(WidgetEngine.remote(link),link) }
                                    }
                                    Action("本地文件",Icons.Outlined.FolderOpen) { runCatching { local.launch(arrayOf("*/*")) }.onFailure { model.alert("找不到文件选择器") } }
                                }
                            }
                            if (sources.isNotEmpty()) item { Section("订阅清单") }
                            items(sources) { entry ->
                                Entry(entry.name,entry.address.label(),Icons.Outlined.Widgets) {
                                    perform { examine(WidgetEngine.remote(entry.address),entry.address,entry) }
                                }
                            }
                        }
                    }
                }
                val next = if (tab == 1 && rows.isNotEmpty() && !last &&
                    module?.fields?.any { it.name == "page" || it.name == "offset" } == true) page + 1 else null
                FeedNavigation(feed,next,work != null,model.screen == Screen.Widgets && preview == null && drop == null && choose == null) {
                    if (next != null && work == null && page + 1 == next && current != null && module != null &&
                        model.screen == Screen.Widgets) load(current,module,selected,next)
                }
            }
        }
    }
    if (current != null) choose?.let { row ->
        CategoryForm(current,row,{ choose = null }) {
            choose = null; reset(); moduleId = it.id; selected = row.params
            load(current,it,row.params)
        }
    }
    preview?.let { widget ->
        val old = library.find { it.id == widget.id }
        Form(widget.name,{ preview = null }) {
            Text("${widget.author.ifBlank { "未署名" }} · ${widget.version}")
            Text(widget.summary)
            Text(when {
                widget.source == "local" -> "本地文件"
                widget.source.startsWith("builtin:") -> "随应用提供"
                else -> widget.source
            },style = typography.bodySmall)
            Text("SHA-256  ${widget.digest}",style = typography.bodySmall)
            Text(widget.modules.joinToString(" · ") { it.title })
            Text("允许此脚本通过宿主访问公共网络。仅安装你信任的版本。")
            if (old?.digest == widget.digest) Action("已安装 · 打开",Icons.Outlined.Check,true) {
                reset(); tab = 1; active = widget.id; preview = null
            } else Action(if (old == null) "安装组件" else "确认更新",Icons.Outlined.Download,true) {
                preview = null; reset()
                perform {
                    WidgetEngine.install(store,widget)
                    library = WidgetEngine.installed(store)
                    active = widget.id; tab = 1; moduleId = ""
                }
            }
        }
    }
    drop?.let { widget ->
        Confirm("移除组件？","频道会保留对应栏目，稍后可以重新绑定。","移除",{ drop = null }) {
            reset(); WidgetEngine.remove(store,widget)
            if (store.string("preferredWidget") == widget.id) store.put("preferredWidget",null)
            library = WidgetEngine.installed(store); active = ""; moduleId = ""; drop = null
        }
    }
}

@Composable internal fun WidgetFields(module: Module, values: Map<String,String>, board: Boolean, update: (Map<String,String>) -> Unit) {
    val data = module.form(values,board)
    module.fields.filter { it.name in data && it.type != "constant" && it.name !in setOf("page","offset","count") }.forEach { p ->
        val v = data[p.name].orEmpty()
        if (p.extras.isNotEmpty()) {
            Text(p.title,style = typography.labelMedium)
            Tags(p.extras.map { it.name },p.extras.indexOfFirst { it.value == v }) { update(values + (p.name to p.extras[it].value)) }
        } else if (!board) {
            if (p.type == "boolean") Toggle(p.title,checked = v.toBoolean()) { update(values + (p.name to it.toString())) }
            else Field(p.title,v,number = p.type == "number") { update(values + (p.name to it)) }
        }
    }
}
@Composable internal fun CategoryForm(widget: Widget,row: WidgetRow,dismiss: () -> Unit, open: (Module) -> Unit) {
    val targets = widget.modules.filter { m ->
        m.type !in setOf("category","search") && (row.next.isBlank() || row.next == m.id) &&
            row.params.keys.all { name -> m.fields.any { it.name == name } }
    }
    Form(row.film.name,dismiss) {
        if (targets.isEmpty()) Text("没有声明能接收这组参数的片单。")
        targets.forEach { target -> Action(target.title,Icons.Outlined.Movie) { open(target) } }
    }
}
