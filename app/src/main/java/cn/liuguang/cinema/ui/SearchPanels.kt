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
    val all = remember(sites) { sites.mapTo(linkedSetOf()) { it.hash } }
    var draft by remember(all) { mutableStateOf(all.filterTo(linkedSetOf()) {
        matchesScope(it,model.searchScope,model.searchSubset)
    }.toSet()) }
    var term by remember { mutableStateOf("") }
    val groups = remember(sites,term,names) {
        val q = term.trim()
        sites.filter { it.name.contains(q,true) || names[it.source]?.contains(q,true)==true }.groupBy { it.source }
    }
    CinemaSheet("搜索范围",close,focusClose=true) {
        Field("查找仓库或站点",term,limit=64) { term=it }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text("已选 ${draft.size} / ${all.size} 站",Modifier.weight(1f),style=typography.bodyMedium)
            TextButton({ draft=all }) { Text("全选") }
            TextButton({ draft=emptySet() }) { Text("清空") }
        }
        FeedList(Modifier.fillMaxWidth().weight(1f,false),tvBack=false) {
            if (groups.isEmpty()) item { Text("没有匹配的站点",Modifier.padding(12.dp)) }
            groups.forEach { (origin,rows) ->
                item(key="repo:$origin") {
                    val keys = remember(rows) { rows.mapTo(hashSetOf()) { it.hash } }
                    val count = keys.count { it in draft }
                    Row(Modifier.fillMaxWidth().heightIn(min=52.dp).clip(radius)
                        .clickable(role=Role.Button) { draft=if (count==keys.size) draft-keys else draft+keys }
                        .padding(horizontal=10.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(names[origin]?.takeIf { it.isNotBlank() } ?: "其他站点",Modifier.weight(1f),
                            maxLines=2,overflow=TextOverflow.Ellipsis,style=typography.titleMedium,fontWeight=FontWeight.Bold)
                        Text(if(count==keys.size) "取消本组  $count" else "全选本组  $count/${keys.size}",
                            color=palette.primary,style=typography.labelLarge)
                    }
                }
                items(rows,key={it.hash}) { site ->
                    val chosen = site.hash in draft
                    Row(Modifier.fillMaxWidth().heightIn(min=50.dp).focusRing(radius).clip(radius)
                        .toggleable(chosen,role=Role.Checkbox) { draft=if(it) draft+site.hash else draft-site.hash }
                        .padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(chosen,null)
                        Text(site.name,Modifier.padding(start=14.dp),maxLines=2,overflow=TextOverflow.Ellipsis,
                            style=typography.bodyMedium)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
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
        TextButton({ refine=true },enabled=state.results.isNotEmpty()) {
            Icon(Icons.Outlined.Tune,null,Modifier.size(18.dp))
            Text(if(filter.applied) " 已筛选" else " 筛选")
        }
    }
    if (refine) SearchFilterSheet(state.results,filter,{ refine=false },change)
    if (status) CinemaSheet("逐站进度",{ status=false }) {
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
                    }) { Text("验证") }
                    else if (row.failed) TextButton({ model.retrySearchSite(id) }) { Text("重试") }
                    else if (row.phase==SearchPhase.Complete) Icon(Icons.Outlined.Check,null,Modifier.size(20.dp),tint=palette.secondary)
                }
            }
        }
    }
}
