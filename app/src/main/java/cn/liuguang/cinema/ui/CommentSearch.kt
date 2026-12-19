@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable internal fun MatchComments(state: Overlay, item: Playback) = key(item.historyKey) {
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val client = remember {
        CommentCatalog(
            credentials = { state.store.string(CommentCatalog.KEY) },
            relay = { state.store.string(CommentCatalog.RELAY_KEY) }
        ).also { it.archive=state.store.commentSession(refresh=true) }
    }
    val revision by state.store.revision.collectAsState()
    val pref = remember(revision) { CommentPreference.read(state.store) }
    val selected = remember { mutableIntStateOf(if (item.film.site == "bili") 3 else 0) }
    val preferred = remember { CommentMatcher.episodeNumber(item) }
    val edition = remember(item.film,item.line,item.index) { CommentEdition(item) }
    val options = remember(pref) { listOf(pref.aggregate) + CommentSource.entries.map { listOf(it) } }
    val sources = options[selected.intValue]
    val bili = selected.intValue == 3
    val original = remember { CommentMatcher.title(item) }
    var name by remember { mutableStateOf(original) }
    var code by remember { mutableStateOf(item.film.id.takeIf { item.film.site == "bili" }.orEmpty()) }
    val term = if (bili) code else name
    var shows by remember { mutableStateOf<List<CommentSeries>>(emptyList()) }
    var show by remember { mutableStateOf<CommentSeries?>(null) }
    var episodes by remember { mutableStateOf<List<CommentEpisode>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var work by remember { mutableStateOf<Job?>(null) }
    val busy = work?.isActive == true
    fun reset() {
        work?.cancel()
        work = null
        shows = emptyList()
        episodes = emptyList()
        show = null
        status = ""
    }
    fun submit(block: suspend () -> Unit) {
        keyboard?.hide()
        work?.cancel()
        work = scope.launch {
            try { block() }
            catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) { status = ex.forUser() }
            finally { if (work == coroutineContext[Job]) work = null }
        }
    }
    fun open(entry: CommentSeries, all: Boolean = false) {
        show = entry
        status = ""
        expanded = false
        submit {
            val list = client.episodes(entry,preferred,all)
            currentCoroutineContext().ensureActive()
            episodes = list.sortedByDescending { preferred != null && it.number == preferred }
            expanded = all || list.size > entry.embedded.size
            if (list.isEmpty()) status = "没有可用的分集"
            else if (preferred != null && list.none { it.number == preferred }) status = "未确定当前集，请选择分集"
        }
    }
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(14.dp,4.dp,14.dp,26.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Tags(listOf("聚合") + CommentSource.entries.map { it.label },selected.intValue) { index ->
                if (index != selected.intValue) { reset(); selected.intValue = index }
            }
        }
        item {
            Field(if (bili) "BV、av 或 ss 编号" else "搜索片名",term,limit = 80) {
                reset()
                if (bili) code = it else name = it
            }
        }
        item {
            Text("仅向${sources.joinToString("、") { it.label }}发送${if(bili) "编号" else "检索词"}。选集后加载弹幕，不上传文件。",
                style = typography.bodySmall,color = palette.onSurfaceVariant)
        }
        item {
            val dandanReady = state.store.string(CommentCatalog.KEY).isNotBlank() ||
                state.store.string(CommentCatalog.RELAY_KEY).isNotBlank() ||
                CommentCatalog.DEFAULT_RELAY.isNotBlank()
            if (sources.isEmpty()) Text("已关闭所有聚合来源，可单独选择来源或在匹配设置里开启。")
            else if (CommentSource.Dandan in sources && !dandanReady) {
                Action("设置弹弹play 凭据",Icons.Outlined.Key) {
                    state.dismissDrawer()
                    state.model.go(cn.liuguang.cinema.Screen.Caption)
                }
            } else if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({ reset() }) { Text("取消查询") }
            } else Action("搜索弹幕",Icons.Outlined.Search,true,term.isNotBlank()) {
                reset()
                submit {
                    val result = client.search(term,sources)
                    currentCoroutineContext().ensureActive()
                    shows = result.shows.sortedByDescending(edition::accepts)
                    status = when {
                        result.unavailable.size == 1 && sources.size == 1 -> result.failures.values.first()
                        result.unavailable.size == sources.size -> "来源暂不可用，请核对输入或更换来源"
                        result.shows.isEmpty() -> "没有匹配结果，试试去掉年份或季数"
                        result.unavailable.isNotEmpty() -> result.unavailable.joinToString("、") { it.label } + " 暂不可用"
                        else -> ""
                    }
                }
            }
        }
        if (status.isNotEmpty()) item { Text(status,style = typography.bodySmall,color = palette.onSurfaceVariant) }
        val series = show
        if (series == null) {
            itemsIndexed(shows) { _, entry ->
                val caution = if (edition.accepts(entry)) "" else " · 可能是其他版本"
                Entry(entry.title,entry.description+caution,Icons.Outlined.Forum) {
                    open(entry)
                }
            }
        } else {
            item {
                Entry(series.title,"${series.description} · 返回片名列表",Icons.Outlined.SwapHoriz) {
                    work?.cancel(); work = null; show = null; episodes = emptyList(); status = ""
                }
            }
            if (series.source in listOf(CommentSource.Tencent,CommentSource.Iqiyi) && !expanded && !busy) item {
                TextButton({ open(series,true) }) { Text("加载完整选集") }
            }
            itemsIndexed(episodes) { _, episode ->
                val same = edition.accepts(series) && edition.compatibleLength(episode,state.duration) &&
                    episode.number != null && episode.number == preferred
                val length = if (episode.durationMs>0) formatTime(episode.durationMs)+" · " else ""
                Entry(episode.title,length+if (same) "与当前集数相同" else "加载本集弹幕",
                    if (same) Icons.Outlined.CheckCircle else Icons.Outlined.ChatBubbleOutline) {
                    if (state.engine.current?.historyKey == item.historyKey) {
                        state.attach(client, CommentMatch(series.source,episode,series.title))
                        state.dismissDrawer()
                    }
                }
            }
        }
    }
}

@Composable internal fun FollowComments(state: Overlay, item: Playback) {
    val window = state.window ?: return
    if (!state.showComments || state.activity.inPip || !state.model.showing(cn.liuguang.cinema.Screen.Player)) return
    LaunchedEffect(window,item.historyKey) {
        fun current() = state.window === window && item.historyKey == state.engine.current?.historyKey
        snapshotFlow { state.commentStyle.stamp(state.pos).coerceAtLeast(0L) }
            .distinctUntilChanged { a, b -> window.slot(a) == window.slot(b) }
            .collectLatest { stamp ->
                if (!current()) return@collectLatest
                delay(130)
                val source = window.match.source.label
                try {
                    window.update(stamp,state.duration) { cues ->
                        if (current()) {
                            val first = state.commentStatus == "正在加载弹幕…"
                            state.comments = cues
                            state.commentStatus = if (cues.isEmpty()) "当前时段暂无弹幕" else "$source · ${window.match.episode.title} · ${cues.size} 条"
                            if (first) state.model.alert(if (cues.isEmpty()) state.commentStatus else "已载入 $source 弹幕")
                        }
                    }
                } catch (ex: CancellationException) { throw ex }
                catch (ex: Exception) {
                    if (current()) {
                        val failure = "$source 弹幕读取失败"
                        if (state.commentStatus != failure) state.model.alert(failure)
                        state.commentStatus = failure
                    }
                }
            }
    }
}

@Composable internal fun MatchingControls(model: cn.liuguang.cinema.CinemaModel, playback: Boolean, rematch: (() -> Unit)?) {
    val store=model.store
    val revision by store.revision.collectAsState()
    val settings=remember(revision) { CommentPreference.read(store) }
    val choices=CommentPreference.choices
    val order=settings.order.split(',')
    val aggOrder=settings.aggregateOrder
    ChoiceRow("弹幕来源",choices.values.toList(),choices.keys.indexOf(settings.source)) {
        store.put("dm.source",choices.keys.elementAt(it))
    }
    Text("开启弹幕后，每集优先读取来源弹幕。智能匹配会在需要时查询片名，无痕模式下不自动查询。",style=typography.bodySmall,color=palette.onSurfaceVariant)
    val cache=remember(revision) { store.flag("dm.cache",true) }
    var used by remember { mutableStateOf<Long?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    LaunchedEffect(cache) { used=store.commentArchive.size() }
    Panel {
        Toggle("缓存在线弹幕","保留 48 小时，未匹配结果保留 15 分钟。最多 160 项、96 MiB，无痕模式下停用。",cache) {
            store.put("dm.cache",it)
        }
        TextButton({
            clearing=true
            scope.launch {
                try {
                    used=store.commentArchive.clear()
                    model.alert(if (used==0L) "弹幕缓存已清理" else "部分缓存未清理，可稍后重试")
                } finally { clearing=false }
            }
        },Modifier.focusRing(),enabled=!clearing) { Text("清理弹幕缓存"+(used?.let { " · "+formatBytes(it) } ?: "")) }
    }
    if (settings.source==CommentPreference.AUTO) {
        Text("智能匹配顺序",style=typography.titleMedium)
        Text("当前：${CommentPreference.describe(settings.order)}（可上下调换优先级）",style=typography.bodySmall,color=palette.onSurfaceVariant)
        Panel {
            order.forEachIndexed { i, key ->
                val label=choices.getValue(key)
                fun move(delta: Int) {
                    val next=order.toMutableList()
                    java.util.Collections.swap(next,i,i+delta)
                    store.put("dm.order",next.joinToString(","))
                }
                Row(Modifier.fillMaxWidth().padding(start=12.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text((i+1).toString(),color=palette.primary,style=typography.labelLarge)
                    Text(label,Modifier.weight(1f).padding(start=6.dp),style=typography.titleMedium)
                    IconButton({ move(-1) },Modifier.focusRing(),enabled=i>0) { Icon(Icons.Outlined.KeyboardArrowUp,"上移$label") }
                    IconButton({ move(1) },Modifier.focusRing(),enabled=i<order.lastIndex) { Icon(Icons.Outlined.KeyboardArrowDown,"下移$label") }
                }
            }
        }
    }
    if (settings.source==CommentPreference.ORIGINAL) {
        Text("仅使用本集自带或手动导入的弹幕。",style=typography.bodySmall)
    } else if (playback && rematch!=null) {
        Text("调整来源或匹配顺序后自动生效，也可立即按新顺序重新匹配。",style=typography.bodySmall,color=palette.onSurfaceVariant)
        Action("按当前顺序重新匹配",Icons.AutoMirrored.Outlined.ManageSearch,true,onClick=rematch)
    }
    Text("聚合弹幕源与顺序",style=typography.titleMedium)
    Text("可分别开关，并上下调换各聚合源的优先顺序。",style=typography.bodySmall,color=palette.onSurfaceVariant)
    Panel {
        aggOrder.forEachIndexed { i, provider ->
            val enabled = provider in settings.aggregate
            fun moveProvider(delta: Int) {
                val next = aggOrder.toMutableList()
                java.util.Collections.swap(next, i, i + delta)
                store.put(CommentPreference.AGGREGATE_ORDER_KEY, CommentPreference.encodeAggregateOrder(next))
            }
            Row(Modifier.fillMaxWidth().padding(start=12.dp,end=8.dp,top=2.dp,bottom=2.dp),
                verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(2.dp)) {
                Text((i+1).toString(),color=if (enabled) palette.primary else palette.onSurfaceVariant,style=typography.labelLarge)
                Text(provider.label,Modifier.weight(1f).padding(start=6.dp),
                    color=if (enabled) palette.onSurface else palette.onSurfaceVariant,style=typography.titleMedium)
                IconButton({ moveProvider(-1) },Modifier.focusRing(),enabled=i>0) { Icon(Icons.Outlined.KeyboardArrowUp,"上移${provider.label}") }
                IconButton({ moveProvider(1) },Modifier.focusRing(),enabled=i<aggOrder.lastIndex) { Icon(Icons.Outlined.KeyboardArrowDown,"下移${provider.label}") }
                Switch(enabled, { store.put(CommentPreference.switch(provider), it) })
            }
        }
    }
    if (settings.aggregate.isEmpty()) Text("聚合来源已全部关闭，智能匹配时跳过该组。",style=typography.bodySmall)
}

internal class CommentRequest(val key: String, val automatic: Boolean, val preferences: CommentPreference)

@Composable internal fun SmartComments(state: Overlay, item: Playback, pref: CommentPreference, privateMode: Boolean) {
    val request=state.request ?: return
    val visible=state.showComments && !state.activity.inPip && state.model.showing(cn.liuguang.cinema.Screen.Player)
    LaunchedEffect(item.historyKey,request,visible,pref,privateMode) {
        fun current() = state.request===request && state.engine.current?.historyKey==request.key
        if (!current()) return@LaunchedEffect
        if (!visible || pref!=request.preferences || request.automatic && privateMode) {
            state.cancelMatch()
            return@LaunchedEffect
        }
        val hasAccount=state.store.string(CommentCatalog.KEY).isNotBlank() ||
            state.store.string(CommentCatalog.RELAY_KEY).isNotBlank() ||
            CommentCatalog.DEFAULT_RELAY.isNotBlank()
        val groups=pref.groups(hasAccount)
        val api=CommentCatalog(
            credentials={ state.store.string(CommentCatalog.KEY) },
            relay={ state.store.string(CommentCatalog.RELAY_KEY) }
        ).also {
            it.archive=state.store.commentSession(refresh=!request.automatic)
            if (request.automatic && pref.source==CommentPreference.AUTO) it.health=state.store.commentHealth
        }
        try {
            if (groups.isEmpty()) throw UserProblem(if (pref.source==CommentPreference.DANDAN)
                "请先设置弹弹play 凭据或签名中继" else "请先启用弹幕来源")
            val found=CommentMatcher.match(api,item,groups,state.commentStyle.stamp(state.pos),state.duration) {
                if (current()) state.searchStatus="正在匹配 · $it"
            }
            ensureActive()
            if (!current()) return@LaunchedEffect
            if (found==null) {
                state.lastMatchedPref = pref
                throw UserProblem("未找到确定的分集，请手动搜索")
            }
            state.clearComments()
            state.window=found.window
            state.comments=found.cues
            state.lastMatchedPref=pref
            state.commentStatus="${found.window.match.source.label} · ${found.window.match.episode.title} · ${found.cues.size} 条"
            if (!request.automatic) state.model.alert("已匹配 ${found.window.match.source.label} 弹幕")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (current()) {
                state.request=null
                state.lastMatchedPref=pref
                state.searchStatus=e.forUser()
                if (!request.automatic) state.model.alert(state.searchStatus)
            }
        }
    }
}
