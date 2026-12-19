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
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.data.*
import com.journeyapps.barcodescanner.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable fun Sources(model: CinemaModel) {
    val context = LocalContext.current
    val repos by model.catalog.entries.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val pending = remember(repos,generation) { model.catalog.pending(repos) }
    var input by remember { mutableStateOf("") }
    val addresses = remember(input) { RepositoryInput.addresses(input) }
    var confirmBatch by remember { mutableStateOf<List<String>?>(null) }
    var editing by remember { mutableStateOf<Repository?>(null) }
    var metered by remember { mutableStateOf(model.store.flag("repo.metered")) }
    var remove by remember { mutableStateOf<Repository?>(null) }
    var expanded by rememberSaveable { mutableStateOf("") }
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
    val camera = rememberCameraAccess()
    val scanOrigin = rememberScanAnchor()
    val scan = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let { input = it.trim() } }
    val tv = LocalLayout.current.tv
    Column(Modifier.fillMaxSize()) {
        Head("片源管理", { model.back() }, actions = {
            if (tv) Tool(Icons.Outlined.QrCode2, "手机扫码推送仓库与资源") { model.promptTvPush = true }
            else {
                Tool(Icons.Outlined.QrCode2, "局域网扫码推送") { model.promptTvPush = true }
                Tool(Icons.Outlined.QrCodeScanner, "扫码填写仓库地址", scanOrigin) { camera {
                    runCatching { scan.openScanner("扫描仓库地址",scanOrigin) }
                        .onFailure { model.alert("未能打开相机，可直接输入仓库地址") }
                } }
            }
        })
        LazyColumn(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 820.dp).fillMaxSize().testTag("source-manager"), contentPadding = PaddingValues(LocalLayout.current.edge),
            verticalArrangement = Arrangement.spacedBy(13.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Section("导入 TVBox 仓库")
                    OutlinedTextField(input, { input = it.take(262144) }, Modifier.fillMaxWidth().opticalTouch(radius,Optic.Control,false), label = { Text("链接或配置文本") },
                        shape = radius, maxLines = 4, trailingIcon = if (input.isEmpty()) null else ({
                            Tool(Icons.Outlined.Close, "清除") { input = "" }
                        }))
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
                        Action("本地文件", Icons.Outlined.FolderOpen, modifier = Modifier.weight(1f), enabled = !model.busy) { runCatching { local.launch(arrayOf("*/*")) }.onFailure { model.alert(if(tv) "系统没有文件选择器，可使用旁边的扫码推送或输入仓库地址" else "找不到文件选择器，可输入仓库地址") } }
                        if (tv) Action("扫码推送", Icons.Outlined.QrCode2, modifier = Modifier.weight(1f), enabled = !model.busy) { model.promptTvPush = true }
                    }
                    Text("每行一条仓库链接。本机站点组件自动校验并启用；电脑同步的组件需单独核对。", color = palette.onSurfaceVariant, style = typography.bodySmall)
                    if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (model.busy) TextButton({ model.cancelImport() }) { Text("取消") }
                }
            }
            if (pending.isNotEmpty()) item {
                Panel {
                    val peer = pending.filter { it.first.fromPeer }
                    val local = pending.filterNot { it.first.fromPeer }
                    if (local.isNotEmpty()) Entry("本机组件准备","${local.size} 个组件自动启用 · 点击重试准备",Icons.Outlined.Refresh) {
                        if (!model.busy) model.prepareDirectories()
                    }
                    if (peer.isNotEmpty()) Entry("核对电脑同步组件","${peer.size} 个组件 · 涵盖 ${peer.sumOf { it.count }} 个站点",Icons.Outlined.VerifiedUser) {
                        if (!model.busy) model.prepareDirectories()
                    }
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
                val modules = repo.uzModules.filter { it.contains(keyword.trim(),true) }
                item(key = repo.id + "-find") {
                    QuickSearch(keyword,if (repo.uzModules.isNotEmpty()) "筛选站点和 UZ 扩展" else "筛选 ${repo.sites.size} 个站点") { keyword = it }
                }
                if (activeSites.isEmpty() && modules.isEmpty()) item { Hint("没找到匹配的站点") }
                if (modules.isNotEmpty()) {
                    item { Hint("以下 ${modules.size} 个扩展依赖 UZ 运行环境，仅展示清单，不参与搜索与播放。") }
                    items(modules.chunked(6)) { group ->
                        Text(group.joinToString("\n"),Modifier.padding(horizontal = 14.dp),
                            style = typography.bodyMedium,color = palette.onSurfaceVariant)
                    }
                }
                items(activeSites) { site ->
                    val authorized = remember(generation, site) { model.catalog.authorized(site) }
                    Panel {
                        Entry(site.name, when {
                            site.curated -> "内置片单 · 可搜索其他来源"
                            authorized && site.script -> "已启用 · ${site.scriptSource?.typeName}"
                            authorized && site.requiresDirectory -> "已启用 · Android 目录"
                            authorized -> if (site.offersSearch) "可浏览与搜索" else "仅浏览"
                            LocalDirectoryPolicy.needsAuto(site) -> "打开时自动启用共用组件"
                            site.requiresDirectory -> "确认后启用共用组件"
                            else -> "没有可用的原生目录"
                        }, if (model.selected?.hash == site.hash) Icons.Outlined.CheckCircle else Icons.Outlined.Movie) {
                            model.chooseSite(site)
                        }
                        if (site.requiresDirectory && authorized) {
                            FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (SiteAccounts.eligible(site) && !model.store.flag("private"))
                                    TextButton({ model.managingSite = site }) { Text("本站账号") }
                                TextButton({ model.prepareDirectories(listOf(repo),site,update=true) }) { Text("核对更新") }
                                TextButton({
                                    model.catalog.revoke(site)
                                    model.work { model.catalog.discardStaging() }
                                    model.alert("已撤销这个目录组件的授权")
                                }) { Text("撤销授权") }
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
}

fun scanOptions(prompt: String): ScanOptions = ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    .setPrompt(prompt).setBeepEnabled(false).setOrientationLocked(false)
    .setCaptureActivity(QrScannerActivity::class.java)
