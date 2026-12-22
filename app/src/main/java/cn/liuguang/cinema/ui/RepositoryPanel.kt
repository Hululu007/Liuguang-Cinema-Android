package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable internal fun RepositoryPanel(model: CinemaModel, repo: Repository, expanded: Boolean,
                                           toggle: () -> Unit, edit: () -> Unit) {
    val selected = model.selected
    val active = remember(selected,repo) { repo.sites.firstOrNull { it.hash == selected?.hash } }
    val web = repo.origin.web()
    val failed = repo.attempted > repo.updated
    val tint = if (active == null) palette.secondary else LocalPositive.current
    val status = remember(repo) {
        val updated = if (repo.updated > 0) Instant.ofEpochMilli(repo.updated).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MM/dd HH:mm")) else ""
        listOfNotNull(when {
            !web -> "本机导入"
            failed -> "未更新，保留旧版"
            repo.usingBackup -> "已用备用地址"
            repo.fromPeer -> "来自同步"
            repo.automatic -> "定时刷新"
            else -> "手动刷新"
        },updated.ifBlank { null }).joinToString("  ·  ")
    }
    fun enter() {
        val target = active?.takeIf(model.catalog::authorized) ?: repo.sites.firstOrNull { it.builtIn }
            ?: repo.sites.firstOrNull(model.catalog::authorized) ?: active ?: repo.sites.firstOrNull()
        if (target != null) model.chooseSite(target)
        else if (repo.uzModules.isNotEmpty() && repo.lives.isEmpty()) toggle()
        else repo.lives.firstOrNull()?.let { model.store.put("live.source",it.key); model.go(Screen.Live) }
    }
    Panel {
        Row(Modifier.fillMaxWidth().padding(start = 6.dp,end = 3.dp),verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 72.dp)
                .tvConfirm(LocalLayout.current.tv,repo,::enter) { model.refreshFromRemote(repo) }.focusRing().clip(radius)
                .clickable(role = Role.Button, onClickLabel = "打开仓库") { enter() }.padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                Box(Modifier.size(42.dp).glass(controlRadius,Optic.Control,tint.copy(.12f)),contentAlignment = Alignment.Center) {
                    Icon(when { active != null -> Icons.Outlined.PlayCircle
                        !web -> Icons.Outlined.Folder
                        else -> Icons.Outlined.Layers },null,Modifier.size(24.dp),tint = tint)
                }
                Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(repo.name,style = typography.titleMedium,maxLines = 2,overflow = TextOverflow.Ellipsis)
                    Text(when {
                        active != null -> "当前 · ${active.name}"
                        repo.uzModules.isNotEmpty() -> "${repo.sites.size} 点播 · ${repo.lives.size} 直播 · ${repo.uzModules.size} 个 UZ 扩展"
                        else -> "${repo.sites.size} 个站点 · ${repo.lives.size} 个直播源"
                    },style = typography.labelMedium,color = if (active != null) tint else palette.onSurfaceVariant,
                        maxLines = 1,overflow = TextOverflow.Ellipsis)
                }
            }
            val authTarget = remember(repo) { repo.sites.firstOrNull { SiteAccounts.eligible(it) } }
            if (authTarget != null && !model.store.flag("private"))
                Tool(Icons.Outlined.VerifiedUser,"${repo.name} 账号授权") { model.openUnifiedAuth(authTarget) }
            if (web) IconButton({ model.refreshSource(repo) },Modifier.focusRing(CircleShape),enabled = !model.busy) {
                Icon(Icons.Outlined.Refresh,"刷新${repo.name}",Modifier.size(23.dp))
            }
            Tool(Icons.Outlined.MoreHoriz,"管理${repo.name}",edit)
        }
        HorizontalDivider(Modifier.padding(horizontal = 14.dp),color = palette.outlineVariant.copy(.42f))
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 15.dp,end = 3.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(status,Modifier.weight(1f),style = typography.labelSmall,
                color = if (failed) palette.error else palette.onSurfaceVariant,maxLines = 2,overflow = TextOverflow.Ellipsis)
            if (repo.sites.isNotEmpty() || repo.uzModules.isNotEmpty()) TextButton(toggle,Modifier.focusRing(controlRadius)) {
                Text(if (expanded) "收起" else if (repo.uzModules.isNotEmpty()) "查看清单" else "站点 ${repo.sites.size}",color = palette.secondary)
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,null,Modifier.size(19.dp),tint = palette.secondary)
            } else TextButton({ enter() },Modifier.focusRing(controlRadius)) { Text("看直播",color = palette.secondary) }
        }
    }
}

@Composable internal fun EditRepository(model: CinemaModel, repo: Repository, dismiss: () -> Unit, remove: () -> Unit) {
    var label by remember(repo) { mutableStateOf(repo.name) }
    var backup by remember(repo) { mutableStateOf(repo.backup) }
    var automatic by remember(repo) { mutableStateOf(repo.automatic) }
    var failure by remember(repo) { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val web = repo.origin.web()
    Form("管理仓库",dismiss) {
        Field("仓库名称",label,limit = 80) { label = it; failure = "" }
        if (web) {
            Text("主地址  ${repo.origin.label()}",color = palette.onSurfaceVariant,style = typography.bodySmall,
                maxLines = 2,overflow = TextOverflow.Ellipsis)
            Field("备用地址（可选）",backup,secret = true,paste = true) { backup = it; failure = "" }
            Text("只填写同一仓库的可信镜像。主地址恢复后会优先使用主地址。",style = typography.bodySmall,color = palette.onSurfaceVariant)
            Toggle("定时刷新","每天 6、12、18 点后，在前台空闲时检查",automatic) { automatic = it }
        }
        if (failure.isNotEmpty()) Text(failure,color = palette.error,style = typography.bodySmall)
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(10.dp),verticalAlignment = Alignment.CenterVertically) {
            TextButton(remove,enabled = !saving && !model.busy) { Text("移除仓库",color = palette.error) }
            Action("保存",Icons.Outlined.Check,true,!model.busy && !saving && label.isNotBlank(),Modifier.weight(1f)) {
                model.work {
                    saving = true
                    try {
                        model.catalog.configure(repo,label,backup,automatic)
                        model.store.flush()
                        dismiss()
                        model.alert("仓库设置已保存")
                    } catch (e: UserProblem) { failure = e.forUser() }
                    finally { saving = false }
                }
            }
        }
    }
}
