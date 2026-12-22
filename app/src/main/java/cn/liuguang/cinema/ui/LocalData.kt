package cn.liuguang.cinema.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.player.PlaybackHealth
import cn.liuguang.cinema.player.PlaybackService
import cn.liuguang.cinema.player.WarmCache
import coil3.SingletonImageLoader
import kotlinx.coroutines.*
import java.time.LocalDate

private enum class Transfer { Export, Open, Restore, Diagnostics }

internal object LocalMaintenance {
    val resettableKeys = listOf(
        "theme",Appearance.LIGHT,Appearance.DARK,"scale","motion","optics","tilt","size","layoutMode","backgroundMode","player.inline","mix","tunnel","aac",
        "buffer","weak","ua","routes","preload","adaptive","color","clarity","restoreColor","render","aspect",
        "engine","decoder","speed","seek","intro","outro","timing.global","playback.skipEnabled","resume","next","awake","netPreview","gestureBoost",
        "gestureLight","faceDown","subtitlePlain","danmaku","subSize","subAlpha","subBackground","subPosition","subTone","subBold","subtitleAuto","danmakuSize","danmakuAlpha","dm.speed","dm.area","dm.density",
        "dm.color","dm.advance","dm.bold","dm.outline","dm.top","dm.bottom","dm.scroll","dm.colorful","dm.source","dm.order","dm.cache","dm.special","dm.reverse","dm.shadow","dm.stroke","dm.spacing","dm.tint",
        "ai.international","ai.asr","ai.mt","ai.target","ai.source","ai.dual","ai.liveMt","bili.quality",
        "ui.bilibili.favoriteOrder","ui.bilibili.followStatus","discovery.popular","discovery.suggest",
        "douban.enabled","vod.recommendations","updates.autoCheck","search.concurrency",
        "cloud.accel","cloud.threads","cloud.chunkMb","download.unmetered","downloadHeight","repo.metered",
        "live.source","board.active","preferredWidget","tablet.side","tablet.sideFirst","musicOrder","private", "playback.cleanHls","bili.audio",
        "dm.provider.tencent","dm.provider.iqiyi","dm.provider.aiyifan","dm.provider.renren","dm.aggregate.order")
    val preservedKeys = setOf(
        "accounts","repos","history","favorites","progress","downloads","folders","searches","live",
        "active","recentSites","pinnedSites","bili.session","bili.profile","ai.key",
        "comments.dandan","comments.dandan.relay","seriesTiming","episodeOrders.v1")
    private val resetCloud = setOf("cloud.accel","cloud.threads","cloud.chunkMb")
    val preservedPrefixes = listOf("site.session.","source.","mediaserver.","link.","share.",
        "directory.","script.local.","subtitle.","catalogLayout.","folder.","guide.","live.last.","font.")
    fun preserved(key: String): Boolean =
        key in preservedKeys || key.startsWith("cloud.") && key !in resetCloud ||
            preservedPrefixes.any { key.startsWith(it) }
    fun reset(store: Vault) {
        for (key in resettableKeys) if (!preserved(key)) store.put(key, null)
        store.put("private", null)
    }
}

@Composable private fun ArchiveChoices(data: PortableLibrary, include: Int, restore: Boolean, change: (Int) -> Unit) {
    fun toggle(bit: Int) = change(include xor bit)
    if (data.choices.isNotEmpty()) Toggle("个性偏好","${data.choices.size} 项外观与播放设置",
        include and PREFERENCES != 0) { toggle(PREFERENCES) }
    if (data.history > 0) Toggle("观看进度","${data.history} 条站点记录",include and HISTORY != 0) { toggle(HISTORY) }
    if (data.favorites > 0) Toggle("我的收藏","${data.favorites} 条站点收藏",include and FAVORITES != 0) { toggle(FAVORITES) }
    if (data.repositories.isNotEmpty()) {
        Toggle("公开订阅",if (restore) "联网获取 ${data.repositories.size} 个订阅中尚未导入的仓库" else "${data.repositories.size} 个公开地址，排除备用地址",
            include and REPOS != 0) { toggle(REPOS) }
        if (include and REPOS != 0) Text(data.repositories.map { it.id.label() }.distinct().joinToString(" · "),
            style = typography.bodySmall,color = palette.onSurfaceVariant)
    }
}

@Composable private fun CacheBar(usage: StorageUsage) {
    val colors = listOf(palette.secondary,LocalPositive.current,palette.tertiary,palette.primary)
    val values = listOf(usage.posters,usage.preload,usage.downloads,usage.comments)
    val total = values.sum()
    Column(Modifier.padding(14.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("媒体占用   ${formatBytes(total)}",style = typography.titleLarge)
        Row(Modifier.fillMaxWidth().height(6.dp).background(palette.outline.copy(.16f),glassPill),
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for ((i,size) in values.withIndex()) if (size > 0) {
                Box(Modifier.weight((size.toFloat()/total).coerceAtLeast(.015f)).fillMaxHeight().background(colors[i],glassPill))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("海报","预存","离线","弹幕").forEachIndexed { i,name ->
                Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(7.dp).background(colors[i],glassPill))
                    Text("$name ${formatBytes(values[i])}",style = typography.labelMedium)
                }
            }
        }
    }
}

@Composable internal fun LocalData(model: CinemaModel) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    var mode by remember { mutableStateOf<Transfer?>(null) }
    var include by remember { mutableIntStateOf(ALL xor REPOS) }
    var archive by remember { mutableStateOf<PortableLibrary?>(null) }
    var encrypted by remember { mutableStateOf<ByteArray?>(null) }
    var report by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var storage by remember { mutableStateOf<StorageUsage?>(null) }
    var clear by remember { mutableStateOf("") }
    var resetDefaults by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    fun reset() {
        mode = null; password = ""; repeat = ""; archive = null; report = ""; encrypted = null
        error = ""; include = if (model.store.flag("private")) PREFERENCES or FAVORITES else ALL xor REPOS
    }
    fun runTask(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = if (e is android.content.ActivityNotFoundException) "系统没有可用的文件选择器" else e.forUser()
                if (mode == null) model.alert(error)
            } finally { busy = false }
        }
    }
    fun write(uri: Uri?,bytes: ByteArray?,text: String) {
        if (uri == null) return
        if (bytes == null || uri.providerItem() == null) { model.alert("请重新选择导出位置"); return }
        runTask {
            withContext(Dispatchers.IO) {
                resolver.openOutputStream(uri,"wt")?.use { it.write(bytes); it.flush() } ?: throw UserProblem("无法写入所选位置")
            }
            reset()
            model.alert(text)
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        write(it,encrypted,"已保存加密备份")
    }
    val diagnostics = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        write(it,report.takeIf(String::isNotEmpty)?.toByteArray(),"诊断文件已保存")
    }
    val open = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) runTask {
            reset()
            encrypted = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.use { it.bounded(BackupFile.LIMIT) } ?: throw UserProblem("无法读取备份")
            }
            mode = Transfer.Open
        }
    }
    LaunchedEffect(refresh) {
        try { storage = withContext(Dispatchers.IO) { StorageUsage.read(context.applicationContext).copy(comments=model.store.commentArchive.size()) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { model.alert("无法读取缓存统计") }
    }
    SettingsPage(model,Screen.Data) { groups,_ ->
        if ("storage" in groups) section("storage") {
            Panel {
                storage?.let { CacheBar(it) } ?: LinearProgressIndicator(Modifier.fillMaxWidth().padding(14.dp))
                Entry("海报缓存","清除可重新下载的海报与图片缓存",Icons.Outlined.Image) { clear = "posters" }
                Entry("目录与搜索缓存","清除临时目录、搜索与详情缓存",Icons.Outlined.CleaningServices) { clear = "catalog" }
                Entry("弹幕缓存","清理在线弹幕与匹配结果，保留样式和屏蔽规则",Icons.Outlined.Forum) { clear = "comments" }
                Entry("播放预存","清除播放预读分块，不影响离线下载",Icons.Outlined.PlayCircle) { clear = "preload" }
                Entry("搜索记录","清除本机搜索历史关键词",Icons.Outlined.SearchOff) { clear = "search" }
                Entry("管理下载","查看离线剧集和下载进度",Icons.Outlined.Download) { model.go(Screen.Downloads) }
            }
        }
        if ("transfer" in groups) section("transfer") {
            Section("迁移数据")
            Panel {
                Entry("创建加密备份","选择偏好、站点记录、收藏和公开订阅",Icons.Outlined.FileUpload) {
                    runTask {
                        reset()
                        val data = withContext(Dispatchers.IO) { PortableLibrary.capture(model.store,model.catalog) }
                        if (data.size == 0) throw UserProblem("暂无可备份的偏好或站点记录")
                        archive = data
                        mode = Transfer.Export
                    }
                }
                Entry("从文件恢复","预览后合并，已有的较新进度优先",Icons.Outlined.FileDownload) {
                    runTask { open.launch(arrayOf("*/*")) }
                }
                Entry("与电脑同步","配对后选择同步范围",Icons.Outlined.Devices) { model.go(Screen.Link) }
            }
            Text("备份限流光影院 Android 使用。排除账号、密钥、目录代码和本机文件。恢复观看记录时，需有对应站点。",style = typography.bodySmall,color = palette.onSurfaceVariant)
        }
        if ("report" in groups) section("report") {
            Section("播放诊断")
            Panel {
                Entry("预览并导出","本次启动的设备环境与最近 12 次播放性能",Icons.Outlined.MonitorHeart) {
                    runTask {
                        reset()
                        report = withContext(Dispatchers.IO) { deviceReport(context,model.catalog).toString(2) }
                        mode = Transfer.Diagnostics
                    }
                }
                Entry("清空诊断记录","不影响观看历史和进度",Icons.Outlined.DeleteOutline) { clear = "report" }
            }
        }
        if ("reset" in groups) section("reset") {
            Section("恢复默认")
            Panel {
                Entry("恢复默认设置","重置播放、画质、界面、网络与搜索偏好，保留账号、仓库、历史、收藏与离线下载",
                    Icons.Outlined.RestartAlt) { resetDefaults = true }
            }
        }
        if (busy) section("progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    }
    if (clear.isNotEmpty()) {
        val title = when (clear) {
            "posters" -> "清理海报缓存？"
            "catalog" -> "清理目录与搜索缓存？"
            "comments" -> "清理弹幕缓存？"
            "preload" -> "清理播放预存？"
            "search" -> "清除搜索记录？"
            else -> "清空诊断记录？"
        }
        val detail = when (clear) {
            "posters" -> "重新浏览时会按需再次下载海报，不影响收藏、历史和离线下载。"
            "catalog" -> "再次打开分类或搜索会重新请求站点，不影响片源授权与账号。"
            "comments" -> "下次播放时重新加载弹幕，保留样式、屏蔽规则和本地文件。"
            "preload" -> "播放中的预存需先结束播放。离线下载文件将保留。"
            "search" -> "仅清除本机搜索历史关键词。"
            else -> "本次启动记录的播放性能数据将清空。"
        }
        Confirm(title, detail, "清理", { clear = "" }) {
            val kind = clear
            clear = ""
            runTask {
                when (kind) {
                    "posters" -> {
                        val loader = SingletonImageLoader.get(context)
                        loader.memoryCache?.clear()
                        withContext(Dispatchers.IO) { loader.diskCache?.clear() }
                        CoverArt.clearCache(model.store)
                        refresh++
                        model.alert("海报缓存已清理")
                    }
                    "catalog" -> {
                        model.catalog.clearLookupCache(keepVerification=true)
                        model.clearSearch()
                        refresh++
                        model.alert("目录与搜索缓存已清理")
                    }
                    "comments" -> {
                        val remaining=model.store.commentArchive.clear()
                        refresh++
                        model.alert(if (remaining==0L) "弹幕缓存已清理" else "部分缓存未清理，可稍后重试")
                    }
                    "preload" -> {
                        if (PlaybackService.instance.value?.current != null) throw UserProblem("请先结束播放再清理预存")
                        val remaining = WarmCache.clear(context.applicationContext)
                        refresh++
                        model.alert(if (remaining == 0L) "播放预存已清理" else "仍有预存正在使用，稍后可以重试")
                    }
                    "search" -> { model.store.put("searches", null); model.clearSearch(); model.alert("搜索记录已清除") }
                    else -> { PlaybackHealth.clear(); model.alert("诊断记录已清空") }
                }
            }
        }
    }
    if (resetDefaults) Confirm("恢复默认设置？",
        "将重置播放、画质、界面、网络、搜索与内容偏好，以及分集跳过和弹幕样式。账号与登录凭据、仓库、历史、收藏和离线下载都会保留。",
        "恢复默认", { resetDefaults = false }) {
        resetDefaults = false
        runTask {
            LocalMaintenance.reset(model.store)
            model.reloadPreferences()
            if (PlaybackService.instance.value?.current == null) {
                val loader = SingletonImageLoader.get(context)
                loader.memoryCache?.clear()
            }
            refresh++
            model.alert("已恢复默认设置；账号、仓库、历史、收藏与离线下载均已保留")
        }
    }
    mode?.let { step ->
        val title = when (step) {
            Transfer.Export -> "创建备份"
            Transfer.Open -> "解锁备份"
            Transfer.Restore -> "确认恢复范围"
            Transfer.Diagnostics -> "诊断预览"
        }
        Form(title,{ if (!busy) reset() }) {
            val restore = step == Transfer.Restore
            val data = archive
            if (step == Transfer.Diagnostics) {
                Text("仅保存到你选择的位置，不上传。文件不含片名、地址和账号。",style = typography.bodySmall)
                Action("保存诊断文件",Icons.Outlined.Save,true,!busy,Modifier.fillMaxWidth()) {
                    runTask { diagnostics.launch("liuguang-diagnostics-${LocalDate.now()}.json") }
                }
                Text(report,style = typography.bodySmall)
            } else {
                if (data != null) ArchiveChoices(data,include,restore) { if (!busy) include = it }
                if (restore) {
                    Text("选中的偏好会替换本机设置。已开启的电脑同步也会接收更新，缺少站点的记录会跳过。",style = typography.bodySmall)
                } else {
                    Field("备份密码",password,secret = true,limit = 128) { password = it; error = "" }
                    if (step == Transfer.Export) {
                        Field("再次输入",repeat,secret = true,limit = 128) { repeat = it; error = "" }
                        Text("使用至少 8 位密码并妥善保管，忘记后无法找回。",style = typography.bodySmall)
                    }
                }
                val selected = data?.filter(include)
                val valid = (restore || password.length >= 8) && (selected == null || selected.size > 0)
                if (error.isNotEmpty()) Text(error,style = typography.bodySmall,color = palette.error)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Action(when (step) { Transfer.Export -> "选择保存位置"; Transfer.Open -> "预览内容"; else -> "确认合并" },
                    Icons.Outlined.Check,true,valid && !busy,Modifier.fillMaxWidth()) {
                    runTask {
                        if (restore) {
                            val result = requireNotNull(selected).restore(model.store,model.catalog)
                            reset()
                            model.alert("已恢复 ${result.applied} 项，保留本机 ${result.skipped} 项，未恢复 ${result.pending} 项")
                        } else {
                            if (step == Transfer.Export && password != repeat) throw UserProblem("两次输入的密码不同")
                            val secret = password.toCharArray()
                            try {
                                if (step == Transfer.Export) {
                                    encrypted = withContext(Dispatchers.Default) { requireNotNull(selected).seal(secret) }
                                    export.launch("liuguang-${LocalDate.now()}.lgbackup")
                                } else {
                                    val contents = requireNotNull(encrypted)
                                    archive = withContext(Dispatchers.Default) { PortableLibrary.open(contents,secret) }
                                    password = ""; encrypted = null; mode = Transfer.Restore
                                }
                            } finally { secret.fill('\u0000') }
                        }
                    }
                }
            }
        }
    }
}
