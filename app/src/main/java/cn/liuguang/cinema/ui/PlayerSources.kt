@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*

internal fun Overlay.canSwitch(item: Playback): Boolean =
    !item.live && item.cacheId.isEmpty() && model.catalog.find(item.film.site) != null

/** Only a stored checkpoint has a known timeline. A same-episode handoff
 * instead takes the live playback clock when the new source is ready. */
internal fun Playback.withStoredPosition(saved: Resume?): Playback {
    if (saved == null || saved.finished || saved.position <= 0 || live) return this
    return copy(start = saved.resumePosition,savedDuration = saved.duration.coerceAtLeast(0L))
}

/** Commit only if this drawer still belongs to the episode that initiated the search.
 * Read the clock at commit time, including when private viewing disables saved progress. */
internal fun Overlay.switchTo(original: Playback, target: Film, line: Int, index: Int, inherit: Boolean) {
    if (engine.current !== original || model.screen != Screen.Player || drawer != Drawer.Sources) return
    val site = model.catalog.find(target.site)
    if (site == null || !site.changeable || !model.catalog.authorized(site)) {
        model.alert("片源已更改，请重新查找")
        return
    }
    val episode = target.lines.getOrNull(line)?.episodes?.getOrNull(index) ?: return
    if (!episode.url.web() && !episode.url.startsWith("rtsp://") && !EpisodeAddress.needsLookup(site,episode.url)) { model.alert("这个分集没有直连地址"); return }
    val same = inherit && original.samePart(target,line,index)
    val saved = if (same || !store.flag("resume",true)) null else store.resume(target,episode.name)
    val request = Playback(target,line,index,headers = site.headers).withStoredPosition(saved)
    model.requestPlay(request, accept = {
        engine.current === original && model.screen == Screen.Player && drawer == Drawer.Sources
    }) { resolved ->
        model.detail?.takeIf { it.film.identity == original.film.identity }?.let { previous ->
            model.detail = DetailState(target,resolved.line,resolved.index,alternatives = model.alternateChoices(previous,target))
        }
        val playing = engine.failure.isNotEmpty() || player.playWhenReady
        val ready = if (same) resolved.copy(start = engine.handoffPosition()) else resolved
        model.playback = ready
        engine.open(ready,playNow = playing)
        dismissDrawer()
    }
}

@Composable internal fun PlayerSources(state: Overlay, original: Playback) {
    val model = state.model
    var selected by remember(original) { mutableStateOf<Film?>(null) }
    var results by remember(original) { mutableStateOf(emptyList<Film>()) }
    val labels=rememberSourceLabels(model,results)
    var restart by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf<Film?>(null) }
    var line by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf("") }
    LaunchedEffect(original,restart) {
        searching = true
        results = emptyList()
        problem = ""
        model.sourceOptions(original.film,force = restart > 0) { batch ->
            results = (results + batch).distinctBy(Film::identity).sortedByDescending { original.film.sameWorkAs(it) }
        }
        searching = false
    }
    LaunchedEffect(original,reading) {
        val candidate = reading ?: return@LaunchedEffect
        try {
            val full = CoverArt.withPosterBackup(model.readAlternative(candidate),original.film)
            ensureActive()
            if (state.engine.current !== original || state.drawer != Drawer.Sources) return@LaunchedEffect
            val conflict=full.work.conflict(original.film.work)
            val same = conflict==null
            val match = if (same) matchEpisode(full,original.currentLine.name,original.episode.name) else null
            if (match != null && original.samePart(full,match.first,match.second))
                state.switchTo(original,full,match.first,match.second,true)
            else {
                selected = full
                line = 0
                problem = if (same) "没有唯一对应的分集，请选择要播放的集数。" else "${conflict}信息不同，请确认作品。切换后将使用该来源自己的进度。"
            }
        } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { problem = ex.forUser() }
        finally { if (isActive) reading = null }
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val target = selected
        if (target != null) {
            TextButton({ selected = null; problem = "" }) { Text("返回其他来源") }
            Text(target.name,style = typography.titleMedium)
            if (target.subtitle.isNotBlank()) Text(target.subtitle,style = typography.bodySmall,color = palette.onSurfaceVariant)
            Text(problem,style = typography.bodyMedium,color = palette.tertiary)
            if (target.lines.size > 1) Tags(target.lines.map { it.name },line) { line = it }
            val episodes = target.lines[line].episodes
            if (episodes.size == 1) Action(episodes.first().name,Icons.Outlined.PlayArrow,true) {
                state.switchTo(original,target,line,0,false)
            } else EpisodeShelf(model,target,line,-1) { i -> state.switchTo(original,target,line,i,true) }
        } else {
            val now = model.catalog.find(original.film.site)?.name.orEmpty()
            Text(original.title,style = typography.titleMedium,maxLines = 2,overflow = TextOverflow.Ellipsis)
            Text("当前片源  $now  ·  ${original.currentLine.name}",style = typography.bodySmall,color = palette.onSurfaceVariant)
            if (searching || reading != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (problem.isNotBlank()) Text(problem,color = palette.error)
            if (results.isEmpty() && !searching) Hint("暂时没有其他可用片源。","重新查找") { restart++ }
            if (results.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("同一分集可接着当前进度播放",Modifier.weight(1f),style = typography.bodySmall,color = palette.onSurfaceVariant)
                TextButton({ restart++ },enabled = !searching && reading == null) { Text("重新查找") }
            }
            results.forEach { candidate ->
                val label=labels.getValue(candidate.identity)
                Entry(if (candidate == reading) "正在打开  ${label.name}" else label.name,
                    label.description,Icons.Outlined.SwapHoriz) {
                    if (reading == null) { reading = candidate; problem = "" }
                }
            }
        }
    }
}

/** Bind a click to the playback that rendered that episode. A local function reference can
 * compare equal after recomposition, keeping its old owner after a same-episode line switch. */
internal fun Overlay.chooseEpisode(item: Playback, line: Int, i: Int) {
    if (engine.current !== item || model.screen != Screen.Player) return
    val episodes = item.film.lines.getOrNull(line)?.episodes ?: return
    val name = episodes.getOrNull(i)?.name ?: return
    val tier = item.liveTiers.firstOrNull { it.line == line && it.index == i }
    if (tier != null) {
        engine.changeLiveTier(item,tier)
    } else if (line != item.line || i != item.index) {
        val same = !item.live && item.samePart(item.film,line,i)
        val resume = if (!same && !item.live && store.flag("resume",true)) store.resume(item.film,name) else null
        val next = item.selectEpisode(line,i).withStoredPosition(resume)
        model.requestPlay(next,accept = { engine.current === item && model.screen == Screen.Player }) { resolved ->
            // Resolve may involve a network round trip. Re-read both position and pause intent now.
            val playNow = !same || engine.failure.isNotEmpty() || player.playWhenReady
            val ready = if (same && !item.live) resolved.copy(start = engine.handoffPosition()) else resolved
            model.detail?.takeIf { it.film.identity == item.film.identity }?.let { previous ->
                model.detail = previous.copy(line = resolved.line,index = resolved.index,handoff = null)
            }
            model.playback = ready
            engine.open(ready,playNow = playNow)
        }
    }
    if (drawer != null) dismissDrawer() else touch()
}

@Composable internal fun VideoChoices(state: Overlay, item: Playback) {
    val model = state.model
    val film = item.film
    var line by remember(item) { mutableIntStateOf(item.line) }
    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (film.lines.size > 1) {
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Text("线路",Modifier.padding(end = 10.dp),style = typography.labelLarge,color = palette.onSurfaceVariant)
                Box(Modifier.weight(1f)) {
                    Tags(film.lines.map { it.name },line) { target ->
                        if (target == item.line) line = target else {
                            val match = matchEpisode(film,film.lines[target].name,item.episode.name,onlyLine = target)?.second
                            if (match != null && item.samePart(film,target,match)) state.chooseEpisode(item,target,match)
                            else {
                                line = target
                                model.alert("分集不一致，请选择要播放的集数")
                            }
                        }
                    }
                }
            }
        }
        val episodes = film.lines[line].episodes
        if (episodes.size > 1) EpisodeShelf(model,film,line,if (line == item.line) item.index else -1,allowSort = !item.live) { index ->
            state.chooseEpisode(item,line,index)
        }
        else if (episodes.size == 1 && line != item.line) Action(episodes.first().name,Icons.Outlined.PlayArrow,true) { state.chooseEpisode(item,line,0) }
    }
}
