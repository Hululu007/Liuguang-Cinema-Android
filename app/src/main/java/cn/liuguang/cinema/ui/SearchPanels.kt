package cn.liuguang.cinema.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

@Composable internal fun ScopePicker(model: CinemaModel,sites: List<Site>,close: () -> Unit,submit: (Set<String>) -> Unit) {
    val repos by model.catalog.entries.collectAsState()
    val names = remember(repos) { repos.associate { it.origin to it.name } }
    val currentRepo = model.selected?.source.orEmpty()
    val selectedHash = model.selected?.hash.orEmpty()
    val all = remember(sites) { sites.mapTo(linkedSetOf()) { it.hash } }
    val currentRepoHashes = remember(sites,currentRepo) {
        if (currentRepo.isBlank()) emptySet()
        else sites.filter { it.source == currentRepo }.mapTo(linkedSetOf()) { it.hash }
    }
    var draft by remember(all) { mutableStateOf(all.filterTo(linkedSetOf()) {
        matchesScope(it,model.searchScope,model.searchSubset)
    }.toSet()) }
    var term by remember { mutableStateOf("") }
    var tab by remember { mutableIntStateOf(0) } // 0=全部 1=已选 2=当前仓库
    val groups = remember(sites,term,names,tab,draft,currentRepo) {
        val q = term.trim()
        val filtered = sites.filter { site ->
            val matchText = q.isEmpty() || site.name.contains(q,true) || names[site.source]?.contains(q,true) == true
            val matchTab = when (tab) {
                1 -> site.hash in draft
                2 -> currentRepo.isNotBlank() && site.source == currentRepo
                else -> true
            }
            matchText && matchTab
        }
        filtered.groupBy { it.source }.entries.sortedWith(compareBy<Map.Entry<String,List<Site>>> {
            if (currentRepo.isNotBlank() && it.key == currentRepo) 0 else 1
        }.thenBy { entry -> repos.indexOfFirst { it.origin == entry.key }.let { if (it < 0) Int.MAX_VALUE else it } })
    }
    val expanded = remember(currentRepo,repos.size) {
        mutableStateMapOf<String,Boolean>().apply {
            if (currentRepo.isNotBlank()) put(currentRepo,true)
            if (repos.size <= 2) repos.forEach { put(it.origin,true) }
        }
    }
    CinemaSheet("搜索范围",close,focusClose=true) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Field("筛选仓库或站点名称",term,Modifier.weight(1f),limit=64) { term=it }
            if (term.isNotEmpty()) Tool(Icons.Outlined.Close,"清空筛选") { term="" }
        }
        val tabs = buildList {
            add("全部 ${all.size}")
            add("已选 ${draft.size}")
            if (currentRepoHashes.isNotEmpty()) add("当前仓库 ${currentRepoHashes.size}")
        }
        Tags(tabs,tab.coerceAtMost(tabs.lastIndex)) { tab = it }
        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            if (currentRepoHashes.isNotEmpty()) {
                val repoActive = draft == currentRepoHashes
                TextButton({ draft = currentRepoHashes },Modifier.focusRing(controlRadius)) {
                    Text(if (repoActive) "✓ 仅当前仓库" else "仅当前仓库",
                        color = if (repoActive) palette.primary else palette.onSurface)
                }
            }
            if (selectedHash in all) {
                val siteActive = draft.size == 1 && selectedHash in draft
                TextButton({ draft = setOf(selectedHash) },Modifier.focusRing(controlRadius)) {
                    Text(if (siteActive) "✓ 仅当前站" else "仅当前站",
                        color = if (siteActive) palette.primary else palette.onSurface)
                }
            }
            TextButton({ draft = all },Modifier.focusRing(controlRadius)) { Text("全选") }
            TextButton({ draft = (all - draft).ifEmpty { all } },Modifier.focusRing(controlRadius)) { Text("反选") }
            TextButton({ draft = emptySet() },Modifier.focusRing(controlRadius)) { Text("清空") }
        }
        FeedList(Modifier.fillMaxWidth().weight(1f,false),tvBack=false) {
            if (groups.isEmpty()) item {
                Text(if (tab == 1) "尚未勾选任何站点，可点上方「仅当前仓库」或「全选」" else "没有匹配的仓库或站点",
                    Modifier.padding(14.dp),color=palette.onSurfaceVariant)
            }
            groups.forEach { (origin,rows) ->
                val isCurrent = currentRepo.isNotBlank() && origin == currentRepo
                val isOpen = term.isNotBlank() || tab == 2 || (expanded[origin] ?: isCurrent)
                item(key="repo:$origin") {
                    val keys = remember(rows) { rows.mapTo(hashSetOf()) { it.hash } }
                    val count = keys.count { it in draft }
                    Row(Modifier.fillMaxWidth().heightIn(min=52.dp).focusRing(radius).clip(radius)
                        .clickable(role=Role.Button,onClickLabel=if (isOpen) "收起仓库" else "展开仓库") {
                            expanded[origin] = !isOpen
                        }.padding(horizontal=8.dp,vertical=4.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        Icon(if (isOpen) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight,
                            null,Modifier.size(20.dp),tint=palette.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                Text(names[origin]?.takeIf { it.isNotBlank() } ?: "其他站点",
                                    Modifier.weight(1f,false),maxLines=1,overflow=TextOverflow.Ellipsis,
                                    style=typography.titleMedium,fontWeight=FontWeight.Bold)
                                if (isCurrent) Text("当前仓库",style=typography.labelSmall,color=palette.primary)
                            }
                            Text("已选 $count / ${keys.size} 站",style=typography.labelSmall,color=palette.onSurfaceVariant)
                        }
                        TextButton({ draft = if (count == keys.size) draft - keys else draft + keys },
                            Modifier.focusRing(controlRadius)) {
                            Text(if (count == keys.size) "取消本组" else "全选本组",
                                color=palette.primary,style=typography.labelLarge)
                        }
                    }
                }
                if (isOpen) items(rows,key={it.hash}) { site ->
                    val chosen = site.hash in draft
                    val isCurrentSite = site.hash == selectedHash
                    Row(Modifier.fillMaxWidth().heightIn(min=50.dp).focusRing(radius).clip(radius)
                        .toggleable(chosen,role=Role.Checkbox) { draft=if(it) draft+site.hash else draft-site.hash }
                        .padding(start=22.dp,end=12.dp),verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(chosen,null)
                        Text(site.name,Modifier.weight(1f).padding(start=12.dp),maxLines=2,overflow=TextOverflow.Ellipsis,
                            style=typography.bodyMedium)
                        if (isCurrentSite) Text("当前站",style=typography.labelSmall,color=palette.secondary)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("已选 ${draft.size} / ${all.size} 站（默认优先当前仓库）",Modifier.weight(1f),
                style=typography.bodySmall,color=palette.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
            Action("应用范围",Icons.Outlined.Check,true,draft.isNotEmpty()) { close(); submit(draft) }
        }
    }
}

@Composable private fun SearchFilterSheet(rows: List<Film>,filter: SearchFilter,close: () -> Unit,apply: (SearchFilter) -> Unit) {
    var draft by remember { mutableStateOf(filter) }
    val genres = remember(rows) { rows.map { it.genre }.filter(String::isNotBlank).distinct() }
    val areas = remember(rows) { rows.map { it.work.region }.filter(String::isNotBlank).distinct() }
    val years = remember(rows) { rows.map { it.work.year }.filter(String::isNotBlank).distinct().sortedDescending() }
    Form("筛选与排序",close) {
        Text("排序",style=typography.titleMedium,fontWeight=FontWeight.Bold)
        Tags(SearchSort.entries.map { it.label },draft.sort.ordinal) { draft=draft.copy(sort=SearchSort.entries[it]) }
        if (genres.isNotEmpty()) {
            Text("类型",style=typography.titleMedium,fontWeight=FontWeight.Bold)
            Tags(listOf("全部")+genres,genres.indexOf(draft.genre)+1) { draft=draft.copy(genre=genres.getOrNull(it-1).orEmpty()) }
        }
        if (areas.isNotEmpty()) {
            Text("地区",style=typography.titleMedium,fontWeight=FontWeight.Bold)
            Tags(listOf("全部")+areas,areas.indexOf(draft.area)+1) { draft=draft.copy(area=areas.getOrNull(it-1).orEmpty()) }
        }
        Field("年份",draft.year,limit=4,number=true) { draft=draft.copy(year=it) }
        if (years.isNotEmpty()) Tags(listOf("不限")+years,if (draft.year.isBlank()) 0 else
            years.indexOf(draft.year).let { if (it<0) -1 else it+1 }) { draft=draft.copy(year=years.getOrNull(it-1).orEmpty()) }
        Buttons {
            Action("重置") { draft=SearchFilter() }
            Action("应用",Icons.Outlined.Check,true,draft.year.isEmpty() || draft.year.length==4) { close(); apply(draft) }
        }
    }
}

@Composable internal fun SearchSummary(model: CinemaModel,state: SearchState,count: Int,filter: SearchFilter,
                                      change: (SearchFilter) -> Unit) {
    var status by remember { mutableStateOf(false) }
    var refine by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min=48.dp).focusRing(radius).clip(radius)
            .clickable(enabled=state.sites.isNotEmpty(),role=Role.Button,onClickLabel="逐站进度") { status=true },
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            Text("$count 部  ·  已查 ${state.finished}/${state.total} 站" +
                if (state.errors>0) "  ·  ${state.errors} 站失败" else "",Modifier.weight(1f,false),
                color=palette.onSurfaceVariant,style=typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ExpandMore,"逐站进度",Modifier.size(18.dp),tint=palette.onSurfaceVariant)
        }
        if (filter.applied) Tool(Icons.Outlined.FilterAltOff,"重置筛选") { change(SearchFilter()) }
        TextButton({ refine=true },Modifier.focusRing(controlRadius),enabled=state.results.isNotEmpty()) {
            Icon(Icons.Outlined.Tune,null,Modifier.size(18.dp))
            Text(if(filter.applied) " 已筛选" else " 筛选")
        }
    }
    if (refine) SearchFilterSheet(state.results,filter,{ refine=false },change)
    if (status) CinemaSheet("逐站进度",{ status=false },focusClose=true) {
        var failing by remember { mutableStateOf(false) }
        Tags(listOf("全部 ${state.total}","待重试 ${state.errors}"),if(failing) 1 else 0) { failing=it==1 }
        val records = remember(state.sites,failing) {
            state.sites.entries.filter { !failing || it.value.failed }
        }
        FeedList(Modifier.fillMaxWidth().weight(1f,false),tvBack=false) {
            if (records.isEmpty()) item { Text("没有待重试的站点",Modifier.padding(14.dp)) }
            items(records,key={it.key}) { (id,row) ->
                val text = when (row.phase) {
                    SearchPhase.Queued -> "排队中"
                    SearchPhase.Running -> "正在搜索"
                    SearchPhase.Complete -> if (row.found==0) "没有新结果" else "${row.found} 条结果"
                    SearchPhase.Timeout -> "请求超时"
                    SearchPhase.Failed -> "暂时无法读取"
                    SearchPhase.Verify -> "需要验证"
                    SearchPhase.Expired -> "哔哩哔哩登录已过期"
                    SearchPhase.Forbidden -> "哔哩哔哩账号无访问权限"
                }
                Row(Modifier.fillMaxWidth().heightIn(min=65.dp).padding(horizontal=8.dp,vertical=6.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                        Text(row.name,style=typography.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                        val time = if (row.elapsedMs>0) "  ·  ${row.elapsedMs} ms" else ""
                        val match=if (row.alternate.isEmpty()) "" else "  ·  扩展词「${row.alternate}」"
                        Text("第 ${row.page} 页  ·  $text$time$match",style=typography.bodySmall,
                            color=if(row.failed) palette.error else palette.onSurfaceVariant)
                    }
                    if (row.phase==SearchPhase.Verify) TextButton({
                        status=false
                        model.verifySearchSite(state,id)
                    },Modifier.focusRing(controlRadius)) { Text("验证") }
                    else if (row.failed) TextButton({ model.retrySearchSite(id) },Modifier.focusRing(controlRadius)) { Text("重试") }
                    else if (row.phase==SearchPhase.Complete) Icon(Icons.Outlined.Check,null,Modifier.size(20.dp),tint=palette.secondary)
                }
            }
        }
    }
}
