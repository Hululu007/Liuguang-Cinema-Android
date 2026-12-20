package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistAddCheck
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*

@Composable internal fun rememberEpisodeOrder(model: CinemaModel, film: Film, index: Int): EpisodeOrder {
    val revision by model.store.episodeOrders.revision.collectAsState()
    return remember(film,index,revision) { model.store.episodeOrders.get(film,index) }
}

@Composable internal fun EpisodeSortButton(model: CinemaModel, film: Film, index: Int, order: EpisodeOrder) {
    key(film.identity,index,film.lines[index]) {
        var opened by remember { mutableStateOf(false) }
        IconButton({ opened = true },Modifier.focusRing()) {
            Icon(if (order.enabled) Icons.AutoMirrored.Outlined.PlaylistAddCheck else Icons.AutoMirrored.Outlined.Sort,
                if (order.enabled) "分集重排已开启" else "分集重排",
                tint=if (order.enabled) LocalDaylight.current.mark else palette.onSurfaceVariant)
        }
        if (opened) EpisodeSortSheet(model,film,index,order) { opened = false }
    }
}

@Composable private fun EpisodeSortSheet(model: CinemaModel, film: Film, index: Int, order: EpisodeOrder, close: () -> Unit) {
    val line = film.lines[index]
    var enabled by remember { mutableStateOf(order.enabled) }
    var pins by remember { mutableStateOf(order.pinned) }
    val rank = remember(pins) { pins.withIndex().associate { it.value to it.index + 1 } }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val auto by produceState<List<Int>?>(null,line) {
        value = withContext(Dispatchers.Default) { line.episodeIndex.arrange("").indices }
    }
    CinemaSheet("分集重排",close) {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).focusRing()
            .toggleable(enabled,enabled=!saving,role=Role.Checkbox) { enabled = it },
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Checkbox(enabled,null)
            Text("按季集重排",style=typography.titleMedium)
        }
        val hint = when {
            !enabled -> "使用站点顺序。保存后会清除此作品的手动排序。"
            else -> "本机记住这部作品的顺序。按勾选先后排到本线路最前，其余按季集号排列。"
        }
        val rows = if (enabled) auto else line.episodeIndex.original.indices
        if (rows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        FeedList(Modifier.fillMaxWidth().weight(1f,false).heightIn(max=430.dp),tvBack=false,
            verticalArrangement=Arrangement.spacedBy(3.dp)) {
            item { Text(hint,style=typography.bodySmall,color=palette.onSurfaceVariant) }
            items(rows.orEmpty(),key={ it }) { i ->
                val pos = rank[i].takeIf { enabled }
                val title = line.episodes[i].name
                Row(Modifier.fillMaxWidth().heightIn(min=50.dp).focusRing()
                    .toggleable(pos != null,enabled=enabled && !saving,role=Role.Checkbox) { checked ->
                        pins = if (checked) pins + i else pins - i
                    }.padding(vertical=6.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    if (enabled) {
                        Checkbox(pos != null,null)
                        if (pos != null) Text(pos.toString(),style=typography.labelLarge,color=LocalDaylight.current.mark)
                    }
                    Text(remember(title) { episodeDisplayName(title) },Modifier.weight(1f).semantics { contentDescription=title },
                        maxLines=2,overflow=TextOverflow.Ellipsis,style=typography.bodyMedium)
                    var show by remember { mutableStateOf(false) }
                    if (show) Form("分集完整名称",{ show=false }) { Text(title) }
                    Tool(Icons.Outlined.Info,"查看分集完整名称") { show=true }
                }
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton({ pins = emptyList() },Modifier.focusRing(),enabled=enabled && !saving && pins.isNotEmpty()) {
                Text(if (pins.isEmpty()) "清空勾选" else "清空勾选（${pins.size}）")
            }
            Action("保存",primary=true,enabled=!saving && rows!=null,modifier=Modifier.weight(1f)) {
                saving=true
                val wanted = pins
                scope.launch {
                    val code = if (enabled) withContext(Dispatchers.Default) {
                        line.episodeIndex.encode(wanted).also { line.episodeIndex.arrange(it) }
                    } else null
                    model.saveEpisodeOrder(film,index,code)
                    close()
                }
            }
        }
    }
}
