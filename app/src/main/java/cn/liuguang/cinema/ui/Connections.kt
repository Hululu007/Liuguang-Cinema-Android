package cn.liuguang.cinema.ui

import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.catalog.DirectoryHost
import cn.liuguang.cinema.data.*
import com.journeyapps.barcodescanner.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable fun Sources(model: CinemaModel) {
    val context = LocalContext.current
    val repos by model.catalog.entries.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    var input by remember { mutableStateOf("") }
    val addresses = remember(input) { RepositoryInput.addresses(input) }
    var confirmBatch by remember { mutableStateOf<List<String>?>(null) }
    var editing by remember { mutableStateOf<Repository?>(null) }
    var metered by remember { mutableStateOf(model.store.flag("repo.metered")) }
    var remove by remember { mutableStateOf<Repository?>(null) }
    var expanded by rememberSaveable { mutableStateOf("") }
    var review by remember { mutableStateOf<Pair<Site, String>?>(null) }
    var requesting by remember { mutableStateOf<Site?>(null) }
    var preparing by remember { mutableStateOf(false) }
    var keyword by rememberSaveable { mutableStateOf("") }
    val local = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) model.work {
            val raw = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { RepositoryTransport.content(it.bounded(RepositoryInput.LIMIT)) }
                    ?: throw UserProblem("无法读取配置文件")
            }
            val links = RepositoryInput.addresses(raw)
            if (links.isNotEmpty()) {
                input = if (links.size > RepositoryInput.ADDRESS_LIMIT) raw else links.joinToString("\n")
                model.alert("已填入文件中的链接，请核对后点导入")
            } else model.importSource("file:" + raw.sha256(), raw, "本地仓库")
        }
    }
    confirmBatch?.let { links ->
        Form("确认这 ${links.size} 个仓库地址", { confirmBatch = null }) {
            Text("按列表顺序保存。已有仓库会更新内容，保留原来的名称和设置。",color=palette.onSurfaceVariant)
            links.forEachIndexed { i,url ->
                val host = runCatching { java.net.URI(url).rawAuthority }.getOrNull() ?: url.label()
                Text("${i+1}  $host",style=typography.bodyLarge)
            }
            Buttons {
                Action("取消") { confirmBatch = null }
                Action("确认导入",Icons.Outlined.Check,primary=true,enabled=!model.busy) {
                    if (confirmBatch === links && addresses == links) {
                        confirmBatch = null
                        model.importAddresses(links)
                    }
                }
            }
        }
    }
    val binary = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        val site = requesting
        if (uri != null && site != null) model.work {
            preparing = true
            try {
                val bytes = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.bounded(DirectoryHost.MAX_JAR) } }
                    ?: throw UserProblem("无法读取组件文件")
                review = site to model.catalog.review(site, bytes)
            } finally { preparing = false }
        }
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let { input = it.trim() } }
    Column(Modifier.fillMaxSize()) {
        Head("片源管理", { model.back() }, actions = {
            Tool(Icons.Outlined.QrCodeScanner, "扫码填写仓库地址") { scan.launch(scanOptions("扫描仓库地址")) }
        })
        LazyColumn(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 820.dp).fillMaxSize().testTag("source-manager"), contentPadding = PaddingValues(LocalLayout.current.edge),
            verticalArrangement = Arrangement.spacedBy(13.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Section("导入 TVBox 仓库")
                    OutlinedTextField(input, { input = it.take(262144) }, Modifier.fillMaxWidth().opticalTouch(radius,Optic.Control,false), label = { Text("链接或配置文本") },
                        shape = radius, maxLines = 4, trailingIcon = {
                            if (input.isEmpty()) PasteButton(262144) { input = it }
                            else Tool(Icons.Outlined.Close, "清除") { input = "" }
                        })
                    val multiple = addresses.size > 1
                    val overflow = addresses.size > RepositoryInput.ADDRESS_LIMIT
                    val access = !addresses.any(LocalNetwork::address) || localAccess("从家庭服务器读取仓库需要本地网络权限。")
                    if (overflow) Text("一次最多导入 ${RepositoryInput.ADDRESS_LIMIT} 个地址，请分批导入",color=palette.error)
                    else if (multiple) Text("已识别 ${addresses.size} 个地址，重复链接已合并",color=palette.secondary,style=typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Action(if (multiple) "批量导入" else "导入", Icons.Outlined.Add, true,
                            access && !overflow && !model.busy && input.isNotBlank(), Modifier.weight(1f)) {
                            val text = input.trim().trim('\uFEFF','\u200B').trim()
                            when {
                                multiple -> confirmBatch = addresses
                                addresses.size == 1 -> model.importSource(addresses.single())
                                text.web() -> model.alert("仓库地址过长，请检查后再试")
                                else -> model.importSource("file:" + text.sha256(), text, "粘贴的仓库")
                            }
                        }
                        Action("本地文件", Icons.Outlined.FolderOpen, modifier = Modifier.weight(1f), enabled = !model.busy) { runCatching { local.launch(arrayOf("*/*")) }.onFailure { model.alert("找不到文件选择器") } }
                    }
                    Text("可一次粘贴多条链接，每行一条。请只导入有权使用的来源，目录代码需单独核对。", color = palette.onSurfaceVariant, style = typography.bodySmall)
                    if (model.busy || preparing) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (model.busy) TextButton({ model.cancelImport() }) { Text("取消") }
                }
            }
            item { Section("已导入 · ${repos.size}") }
            repos.forEach { repo ->
                item(key = repo.id) {
                    RepositoryPanel(model,repo,expanded == repo.id,{
                        expanded = if (expanded == repo.id) "" else repo.id
                        keyword = ""
                    }) { editing = repo }
                }
                if (expanded != repo.id) return@forEach
                val activeSites = repo.sites.filter { it.name.contains(keyword.trim(),true) }
                item(key = repo.id + "-find") { QuickSearch(keyword,"筛选 ${repo.sites.size} 个站点") { keyword = it } }
                if (activeSites.isEmpty()) item { Hint("没找到匹配的站点") }
                items(activeSites) { site ->
                    val authorized = remember(generation, site) { model.catalog.authorized(site) }
                    Panel {
                        Entry(site.name, when {
                            authorized && site.isSpider -> "已授权 · Android 目录"
                            authorized -> if (site.searchable) "可浏览与搜索" else "仅浏览"
                            site.isSpider -> "需要核对目录组件"
                            else -> "没有可用的原生目录"
                        }, if (model.selected?.hash == site.hash) Icons.Outlined.CheckCircle else Icons.Outlined.Movie) {
                            model.select(site); model.go(Screen.Home)
                        }
                        if (site.isSpider && site.directApi.isBlank()) {
                            FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (site.jar.startsWith("https://")) TextButton({
                                    model.work {
                                        preparing = true
                                        try { review = site to model.catalog.review(site) } finally { preparing = false }
                                    }
                                }, enabled = !preparing) { Text(if (authorized) "核对更新" else "核对来源") }
                                TextButton({ requesting = site; runCatching { binary.launch(arrayOf("*/*")) }.onFailure { requesting = null; model.alert("找不到文件选择器") } }, enabled = !preparing) { Text("选择 JAR") }
                                if (authorized) TextButton({ model.catalog.revoke(site); model.alert("已撤销这个目录组件的授权") }) { Text("撤销授权") }
                            }
                        }
                    }
                }
            }
            if (repos.any { it.automatic }) item {
                Toggle("允许用流量定时刷新","适用于已开启定时刷新的仓库",metered) {
                    metered = it
                    model.store.put("repo.metered",it)
                }
            }
            item { Entry("站点解析深度联动", "辅助电脑读取相同仓库中的站点", Icons.Outlined.Computer) { model.go(Screen.Link) } }
        }
    }
    editing?.let { repo ->
        EditRepository(model,repo,{ editing = null }) { editing = null; remove = repo }
    }
    remove?.let { repo ->
        Confirm("移除仓库", "移除「${repo.name}」及其站点？播放历史可以在媒体库中单独管理。", "移除", { remove = null }) {
            model.remove(repo); remove = null
        }
    }
    review?.let { (site, hash) ->
        Confirm("确认信任目录组件", "${site.name} · ${site.jar.label()}\n\nSHA-256\n$hash\n\n请与可信发布者核对摘要。此授权适用于同仓库使用该文件的站点。组件在独立进程中读取目录，可通过宿主访问公共网站。", "信任此版本", { review = null }) {
            model.work { model.catalog.trust(site, hash); if (site.hash == model.selected?.hash) model.load() }
            review = null
        }
    }
}

fun scanOptions(prompt: String): ScanOptions = ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    .setPrompt(prompt).setBeepEnabled(false).setOrientationLocked(false)
