package cn.liuguang.cinema.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*

private data class CheckRow(val state: String = "",val hash: String = "",val selected: Boolean = false,val loading: Boolean = false)
@Composable internal fun DirectoryReview(model: CinemaModel, request: DirectoryRequest) = key(request) {
    val context = LocalContext.current
    val groups = request.groups
    val rows = remember { mutableStateMapOf<String,CheckRow>() }
    val jobs = remember { mutableMapOf<String,Job>() }
    val scope = rememberCoroutineScope()
    var active by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var committing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val chosen = groups.filter { rows[it.id]?.selected == true }
    val ready = groups.count { !rows[it.id]?.hash.isNullOrBlank() }
    val working = rows.values.any { it.loading }
    val total = chosen.sumOf { it.count }
    val pending = groups.sumOf { it.count }

    fun prepare(group: DirectoryGroup, local: android.net.Uri? = null) {
        if (rows[group.id]?.loading == true || committing) return
        rows[group.id] = CheckRow(loading=true)
        jobs[group.id] = scope.launch {
            try {
                val file = if (local == null) null else withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(local)?.use { it.bounded(DirectoryHost.MAX_JAR) }
                        ?: throw UserProblem("无法打开组件文件")
                }
                val digest = model.catalog.review(group.first,file,request)
                ensureActive()
                rows[group.id] = CheckRow(if (local == null) "已核对文件" else "本地文件",digest,selected=true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (isActive) rows[group.id] = CheckRow(e.forUser())
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        val group = groups.firstOrNull { it.id == active }
        active = null
        if (uri != null && group != null) prepare(group,uri)
    }
    LaunchedEffect(request) {
        // Only explicit imports or a user-initiated review reach this sheet. Avoid an unbounded
        // fan-out when an unusual catalog declares a different binary for every site.
        groups.filter { it.online }.take(20).forEach { prepare(it) }
    }
    fun close() {
        if (committing) return
        jobs.values.forEach { it.cancel() }
        model.dismissDirectories(request)
    }
    CinemaSheet(if (request.target == null) "启用仓库站点" else "启用本站",::close) {
        val direct = groups.map { it.owner }.distinctBy { it.id }.sumOf { repo -> repo.sites.count { it.builtIn } }
        Text(buildString {
            if (direct > 0) append("$direct 个站点可直接使用。")
            append("$pending 个站点共用 ${groups.size} 个目录组件。一次确认，同版本无需再选。")
        },style=typography.bodyMedium)
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.fillMaxWidth().weight(1f,false),verticalArrangement=Arrangement.spacedBy(8.dp),
            contentPadding=PaddingValues(vertical=3.dp)) {
            if (ready > 1) item {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("已选 ${chosen.size} / $ready",Modifier.weight(1f),style=typography.labelLarge,color=palette.onSurfaceVariant)
                    TextButton({
                        val all = chosen.size == ready
                        groups.forEach { g -> rows[g.id]?.takeIf { it.hash.isNotBlank() }?.let { rows[g.id] = it.copy(selected=!all) } }
                    },enabled=!committing) { Text(if (chosen.size == ready) "取消全选" else "全选") }
                }
            }
            items(groups,key={ it.id }) { group ->
                val row = rows[group.id] ?: CheckRow()
                val verified = row.hash.isNotEmpty()
                var expanded by remember { mutableStateOf(groups.size == 1) }
                Column(Modifier.fillMaxWidth().glass(radius,Optic.Card).padding(12.dp)) {
                    Row(Modifier.fillMaxWidth().focusRing(radius).clickable(enabled=verified && !committing,role=Role.Checkbox) {
                        rows[group.id] = row.copy(selected=!row.selected)
                    }.heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        if (verified) Checkbox(row.selected,null)
                        else if (row.loading) CircularProgressIndicator(Modifier.size(22.dp),strokeWidth=2.dp)
                        else Icon(Icons.Outlined.Info,null,tint=palette.secondary)
                        Column(Modifier.weight(1f)) {
                            Text(group.title,style=typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Text("${group.typeName} · ${group.address.label()} · ${group.count} 站",style=typography.bodySmall,
                                maxLines=2,overflow=TextOverflow.Ellipsis,color=palette.onSurfaceVariant)
                        }
                        if (verified) Tool(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            if (expanded) "收起摘要" else "查看摘要") { expanded=!expanded }
                    }
                    if (group.manualOnly) Text("含 HTTP 脚本，请与发布者核对摘要后勾选。",style=typography.bodySmall,color=palette.onSurfaceVariant)
                    if (verified) {
                        if (expanded) {
                            Text("${row.state} · ${if (group.addresses.size>1) "组合 " else ""}SHA-256",style=typography.labelMedium,color=palette.secondary)
                            if (group.addresses.size>1) Text("规则文件 · ${group.addresses.last().label()}",style=typography.bodySmall)
                            SelectionContainer { Text(row.hash,fontFamily=FontFamily.Monospace,style=typography.bodySmall) }
                            Text(group.sites.take(4).joinToString("、") { it.name } + if (group.count>4) " 等" else "",
                                maxLines=2,overflow=TextOverflow.Ellipsis,style=typography.bodySmall,color=palette.onSurfaceVariant)
                        }
                    } else if (!row.loading) {
                        if (row.state.isNotEmpty()) Text(row.state,style=typography.bodySmall,color=palette.error)
                        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            if (group.online) TextButton({ prepare(group) },enabled=!committing) {
                                Text(if (row.state.isBlank()) "获取组件" else "重试")
                            }
                            TextButton({
                                active=group.id
                                runCatching { filePicker.launch(arrayOf("*/*")) }.onFailure { active=null; error="无法打开文件选择器" }
                            },enabled=!committing) { Text("选择本地 ${group.fileType}") }
                        }
                    }
                }
            }
            item {
                Text("只启用信任的来源。组件在隔离进程读取目录，可访问公共网站。组件变更后需要重新确认。",
                    color=palette.onSurfaceVariant,style=typography.bodySmall)
            }
        }
        if (error.isNotEmpty()) Text(error,color=palette.error,style=typography.bodyMedium)
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            TextButton(::close,enabled=!committing) { Text("稍后") }
            Action(when {
                committing -> "正在启用"
                total > 0 -> "信任并启用 $total 站"
                working -> "正在核对"
                else -> "选择组件"
            },Icons.Outlined.VerifiedUser,true,!committing && total > 0,Modifier.weight(1f)) {
                jobs.values.forEach { it.cancel() }
                val grants = chosen.map { it.first to requireNotNull(rows[it.id]).hash }
                committing = true
                error = ""
                model.work {
                    try {
                        model.catalog.approve(grants)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        model.directoriesEnabled(request,total)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.forUser() }
                    finally { committing = false }
                }
            }
        }
    }
}
