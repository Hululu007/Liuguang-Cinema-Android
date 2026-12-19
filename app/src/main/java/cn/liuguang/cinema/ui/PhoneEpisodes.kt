package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.Offline
import kotlinx.coroutines.*

private const val groupSize = 30

/** Always return source indexes, including when narrowing a reversed or manually sorted list. */
internal fun indexedEpisodes(line: Line, query: String, reverse: Boolean,
                             order: EpisodeOrder = line.episodeIndex.original): List<Int> {
    val text = query.trim()
    val number = text.toIntOrNull()
    val filtered = when {
        text.isEmpty() -> order.indices
        number != null -> line.episodeIndex.matchNumber(order.indices,number)
        else -> order.indices.filter { line.episodes[it].name.contains(text,true) }
    }
    return if (reverse) filtered.asReversed() else filtered
}

private val variant = Regex("""(?:国语|粤语|日语|英语|双语|原声|配音|中字|双字|无字|杜比视界|杜比|蓝光|原画|4K|8K|(?:480|720|1080|1440|2160)[pP]|HDR10\+?|HDR|DV|HEVC|AVC)""",RegexOption.IGNORE_CASE)
private val fileSuffix = Regex("""\.(?:mkv|mp4|ts|m2ts|webm|mov|avi|flv|wmv|rmvb|m4v|m3u8|mpg|mpeg)$""",RegexOption.IGNORE_CASE)
private val titleSpace = Regex("""\s+""")

/** Bound the card height and retain the differentiating suffix of long filenames.
 * Use code points so a CJK extension or emoji cannot be split in half. */
private fun String.middleLabel(head: Int, tail: Int): String {
    if (codePointCount(0,length) <= head + tail + 1) return this
    return substring(0,offsetByCodePoints(0,head)).trimEnd() + "…" +
        substring(offsetByCodePoints(length,-tail)).trimStart()
}

internal data class EpisodeCell(val index: Int, val label: String, val columns: Int)

/** Estimate the two lines using the current type size. Avoid a separate text
 * layout pass for each item when progress, focus or selection changes. */
private fun episodeUnits(label: String): Float {
    var line = 0f
    var longest = 0f
    var at = 0
    while (at < label.length) {
        val code = label.codePointAt(at)
        at += Character.charCount(code)
        if (code == 10) { longest = maxOf(longest,line); line = 0f; continue }
        line += when {
            code == 32 || code in 44..46 || code == 183 -> .32f
            code in 65..90 -> .73f
            code < 128 -> .60f
            else -> 1f
        }
    }
    return if (longest > 0f) maxOf(longest,line) else if (line <= 10f) line else maxOf(10f,line*.59f)
}

internal fun episodeRows(labels: List<Pair<Int,String>>, columns: Int, cellDp: Float, emDp: Float): List<List<EpisodeCell>> {
    require(columns > 0 && cellDp > 0)
    val rows=mutableListOf<List<EpisodeCell>>()
    var row=mutableListOf<EpisodeCell>()
    var free=columns
    for ((index,label) in labels) {
        val needed=episodeUnits(label)*emDp + 14f
        val span=kotlin.math.ceil((needed+8f)/(cellDp+8f)).toInt().coerceIn(1,columns)
        if (span > free) {
            // Fill any small remainder with the widest title. Preserve the
            // sequence for keyboard focus, reversed order and filtered lists.
            if (free > 0) {
                val widest=row.indices.maxBy { row[it].columns }
                row[widest]=row[widest].copy(columns=row[widest].columns+free)
            }
            rows.add(row)
            row=mutableListOf()
            free=columns
        }
        row.add(EpisodeCell(index,label,span))
        free-=span
    }
    if (row.isNotEmpty()) rows.add(row)
    return rows
}

internal fun episodeDisplayName(name: String, wide: Boolean = false): String {
    val file = cloudFileParts(name)?.first
    val clean = (file ?: name).replace(titleSpace," ").trim().replace(fileSuffix,"").ifBlank { name }
    val key = episodeKey(name).split(':')
    if (key.size != 3 || key[0] != "episode") return if (wide) clean.middleLabel(15,16) else clean.middleLabel(9,10)
    val episode = if (key[1] == "1") "第 ${key[2]} 集" else "第 ${key[1]} 季 · 第 ${key[2]} 集"
    if (clean.length <= 14 && clean.contains('第') && clean != "第${key[2]}集") return clean
    val notes = variant.findAll(clean).map { it.value }.distinct().take(3).joinToString(" ")
    if (notes.isNotBlank()) return episode + "\n" + notes
    if (file != null) cloudFileSize(file)?.let { return episode + "\n" + it }
    return if (clean.length > 16) episode + "\n" + (if (wide) clean.middleLabel(7,9) else clean.middleLabel(4,6)) else episode
}

@Composable private fun EpisodeButton(title: String, current: Boolean, progress: Float,
                                      modifier: Modifier, enabled: Boolean = true, longClick: (() -> Unit)? = null, click: () -> Unit) {
    val shape = RoundedCornerShape(13.dp)
    val fill by animateColorAsState(if (current) LocalDaylight.current.choice else palette.surfaceContainerHigh.copy(.65f),
        tween(if (LocalLayout.current.reduce) 0 else 170),label = "当前分集")
    Box(modifier.heightIn(min = 48.dp).focusRing(shape).clip(shape)
        .glass(shape,Optic.Control,fill).semantics {
            selected = current
            if (progress > 0f) stateDescription = if (progress >= 1f) "已看完" else "已看 ${(progress*100).toInt()}%"
        }.combinedClickable(enabled = enabled,role = Role.Button,onClick = click,onLongClick = longClick),contentAlignment = Alignment.Center) {
        Text(title,Modifier.padding(vertical = 10.dp,horizontal = 6.dp),maxLines = 2,textAlign = TextAlign.Center,overflow = TextOverflow.Ellipsis,
            style = typography.labelMedium,fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
            color = when { !enabled -> palette.onSurfaceVariant.copy(.5f); current -> LocalDaylight.current.onChoice; else -> palette.onSurface })
        if (progress > 0f) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).padding(horizontal = 8.dp)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(if (current) signal else palette.tertiary,glassPill))
        }
    }
}

@Composable internal fun EpisodeShelf(model: CinemaModel, film: Film, lineIndex: Int, current: Int,
                                      selection: Set<Int>? = null, locked: Set<Int> = emptySet(), allowSort: Boolean = true,
                                      onPlay: (Int) -> Unit) {
    val line = film.lines.getOrNull(lineIndex) ?: return
    var fullName by remember(film.identity,lineIndex) { mutableStateOf<String?>(null) }
    fullName?.let { name -> Form("分集完整名称",{ fullName = null }) { Text(name,style = typography.bodyMedium) } }
    var reverse by rememberSaveable(film.identity) { mutableStateOf(false) }
    var search by rememberSaveable(film.identity) { mutableStateOf(false) }
    var text by rememberSaveable(film.identity) { mutableStateOf("") }
    val standard = remember(line) { line.episodes.size > 1 && line.episodes.withIndex().all { (index,episode) ->
        val label = episode.name.trim().removePrefix("第").removeSuffix("集").trim()
        label.toIntOrNull() == index + 1
    } }
    val order = if (allowSort) rememberEpisodeOrder(model,film,lineIndex) else line.episodeIndex.original
    val sortable = allowSort && selection == null && line.episodes.size > 1
    val collection = remember(line, text, reverse, order) { indexedEpisodes(line,text,reverse,order) }
    var page by rememberSaveable(film.identity, lineIndex, current, reverse, text, order) {
        mutableIntStateOf(collection.indexOf(current).coerceAtLeast(0) / groupSize)
    }
    val segments = (collection.size + groupSize - 1) / groupSize
    val active = page.coerceIn(0,(segments - 1).coerceAtLeast(0))
    val shown = remember(collection,active) { collection.drop(active * groupSize).take(groupSize) }
    val revision by model.store.libraryRevision.collectAsState()
    val record = remember(revision) { model.store.progressIndex() }
    if (line.episodes.size == 1 && selection == null) return
    var ranges by remember { mutableStateOf(false) }
    fun segment(index: Int): String {
        val first = index * groupSize
        val last = minOf(first + groupSize - 1,collection.lastIndex)
        return "${order.position(collection[first])+1}–${order.position(collection[last])+1}"
    }
    val layout = LocalLayout.current
    val font = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val span = maxWidth.value / font.coerceAtLeast(1f)
        val required = (if (segments > 1) 299f else 219f) + (if(selection != null) 52f else if (sortable) 48f else 0f) +
            (if(collection.size >= 1000 || layout.tv) 44f else 0f)
        val divided = span < required
        val detail: @Composable RowScope.() -> Unit = {
            Text(if (selection == null) "选集" else "选集下载",
                style = if(span < 243) typography.titleMedium else typography.titleLarge,fontWeight = FontWeight.Bold)
            Text("  共 ${line.episodes.size} 集",Modifier.weight(1f),style = typography.bodySmall,
                color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
        val actions: @Composable RowScope.() -> Unit = {
            if (segments > 1) Box {
                TextButton({ ranges = true },Modifier.heightIn(min=48.dp).focusRing(),contentPadding=PaddingValues(horizontal=7.dp)) {
                    Text(segment(active),style = typography.labelMedium,color=LocalDaylight.current.mark)
                    Icon(Icons.Outlined.ExpandMore,"切换分段",Modifier.size(17.dp),tint=LocalDaylight.current.mark)
                }
                DropdownMenu(ranges,{ ranges=false },Modifier.heightIn(max=354.dp)) {
                    repeat(segments) { i ->
                        DropdownMenuItem({ Text(segment(i)) },{ page = i; ranges = false },
                            leadingIcon = { if (active==i) Icon(Icons.Outlined.Check,"当前分段") })
                    }
                }
            }
            if (line.episodes.size > 8) Tool(if (search) Icons.Outlined.Close else Icons.Outlined.Search,if(search) "收起查集" else "查找集数") {
                search = !search
                if (!search) text = ""
            }
            if (sortable) EpisodeSortButton(model,film,lineIndex,order)
            if (line.episodes.size > 1) TextButton({ reverse = !reverse },Modifier.focusRing().heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.onSurfaceVariant),contentPadding = PaddingValues(5.dp)) {
                Icon(Icons.Outlined.SwapVert,null,Modifier.size(18.dp))
                Text(if(reverse) "正序" else "倒序",style = typography.labelMedium)
            }
        }
        if (divided) Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,content=detail)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment=Alignment.CenterVertically,content=actions)
        } else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) { detail(); actions() }
    }
    if (search) Field("输入集号或集名", text,limit = 60) { text = it }
    if (shown.isEmpty()) Hint("没找到这一集","清除搜索") { text = "" }
    else BoxWithConstraints(Modifier.fillMaxWidth()) {
        val numeric = standard && selection == null
        val labels = remember(line,shown,numeric) {
            shown.map { i -> i to if (numeric) (i+1).toString() else episodeDisplayName(line.episodes[i].name,wide=true) }
        }
        val size = with(LocalDensity.current) { typography.labelMedium.fontSize.toDp().value }
        // Reserve a consistent column for the common two-line number/size
        // format. Only genuinely longer labels need to span adjacent cells.
        val compact = (if (layout.tv) 74.dp else if (numeric) 52.dp else 68.dp) * font.coerceIn(1f,2f)
        val min = if (labels.count { '\n' in it.second }*2 >= labels.size) maxOf(compact,(size*5.5f+14f).dp) else compact
        val cols = ((maxWidth + 8.dp)/(min + 8.dp)).toInt().coerceIn(1,if(layout.tablet || layout.tv) 9 else 6)
        val step = (maxWidth + 8.dp)/cols
        val rows = remember(labels,cols,step,size) { episodeRows(labels,cols,(step.value-8f).coerceAtLeast(1f),size) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    row.forEach { (i,title,span) ->
                        val name = line.episodes[i].name
                        val watched = remember(name,film.identity,record) { record.read(film.identity,name) }
                        EpisodeButton(if (i in locked) "已添加" else title, selection?.contains(i) ?: (i == current),
                            if (selection != null) 0f else if (watched.finished) 1f else watched.progress,
                            Modifier.width((step*span-8.dp).coerceAtLeast(1.dp)).semantics { contentDescription = name },i !in locked && (selection != null || !model.preparingPlayback || i != current),
                            longClick = { fullName = name }) { onPlay(i) }
                    }
                }
            }
        }
    }
}

@Composable internal fun SaveEpisodes(model: CinemaModel, state: DetailState, dismiss: () -> Unit) {
    val context = LocalContext.current
    val line = state.film.lines.getOrNull(state.line) ?: return
    val order = rememberEpisodeOrder(model,state.film,state.line)
    var selected by remember { mutableStateOf(setOf(state.index)) }
    var locked by remember { mutableStateOf(emptySet<Int>()) }
    var ready by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val tracks = listOf(0,1080,720,480)
    var quality by remember { mutableIntStateOf(model.store.string("downloadHeight").toIntOrNull()?.takeIf { it in tracks } ?: 0) }
    LaunchedEffect(state.film.identity, state.line) {
        try {
            val present = Offline.existing(context)
            val site = model.catalog.find(state.film.site)
            locked = withContext(Dispatchers.Default) {
                line.episodes.indices.filter {
                    val p = Playback(state.film,state.line,it)
                    Offline.downloadId(p) in present || !p.episode.url.web() && !EpisodeAddress.needsLookup(site,p.episode.url)
                }.toSet()
            }
            selected = selected - locked
            ready = true
        } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { issue = ex.forUser() }
    }
    CinemaSheet("离线下载",dismiss) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Text(line.name,Modifier.weight(1f),color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
            TextButton({ selected = emptySet() }) { Text("清空") }
            TextButton({ selected = (selected + order.indices.drop(order.position(state.index)).filterNot { it in locked }.take(5)) - locked },
                enabled = ready) { Text("从当前选 5 集") }
        }
        val adaptive = remember(line) { line.episodes.any { it.url.substringBefore('?').substringAfterLast('.').lowercase() in setOf("m3u8","mpd") } }
        if (adaptive) {
            Tags(listOf("最佳画质","1080p","720p","480p"),tracks.indexOf(quality)) {
                quality = tracks[it]
                model.store.put("downloadHeight",quality)
            }
            Text("多档片源按所选上限下载一档。单档保留原画。",style = typography.labelSmall,color = palette.onSurfaceVariant)
        }
        if (issue.isNotBlank()) Hint(issue)
        if (!ready && issue.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (ready) Column(Modifier.weight(1f,false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            EpisodeShelf(model,state.film,state.line,state.index,selected,locked) { i ->
                selected = if (i in selected) selected - i else selected + i
            }
        }
        Action("加入下载 · ${selected.size} 集",Icons.Outlined.Download,true,enabled = ready && selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()) {
            val items = order.indices.filter { it in selected }.map { Playback(state.film,state.line,it,headers = model.catalog.find(state.film.site)?.headers.orEmpty()) }
            dismiss()
            model.work {
                if (items.size > 1) model.alert("正在读取 ${items.size} 集的清晰度")
                var count = 0
                try {
                    for (play in items) { currentCoroutineContext().ensureActive(); Offline.add(context,model.catalog.preparePlayback(play),quality); count++; yield() }
                    model.alert("已添加 $count 集，可在下载管理中查看")
                } catch (ex: CancellationException) { throw ex }
                catch (ex: Exception) { model.alert("已添加 $count 集，" + ex.forUser()) }
            }
        }
    }
}
