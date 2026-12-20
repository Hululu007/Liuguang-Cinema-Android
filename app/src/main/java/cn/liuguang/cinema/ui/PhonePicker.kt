package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.requiresDirectory
import org.json.JSONArray

@Composable internal fun QuickSearch(value: String, hint: String, modifier: Modifier = Modifier,
                                    search: (() -> Unit)? = null, composing: (Boolean) -> Unit = {},
                                    focusChange: (Boolean) -> Unit = {}, confirmComposition: Boolean = false,
                                    change: (String) -> Unit) {
    val day = LocalDaylight.current
    var focused by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(TextFieldValue(value,TextRange(value.length))) }
    val field = if (editing.text == value) editing else TextFieldValue(value,TextRange(value.length))
    SideEffect { if (editing != field) editing = field; composing(field.composition != null) }
    val focus = remember { FocusRequester() }
    BasicTextField(field,{ editing = it; composing(it.composition != null); change(it.text.take(128)) },
        modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused; focusChange(focused) }
            .semantics { contentDescription = hint }.heightIn(min = 48.dp)
            .clip(glassPill).glass(glassPill,Optic.Control,palette.surfaceVariant.copy(.6f))
            .then(if (focused) Modifier.border(1.dp,day.link.copy(.58f),glassPill) else Modifier),
        textStyle = typography.bodyLarge.copy(color = palette.onSurface),singleLine = true,
        cursorBrush = SolidColor(day.link),
        keyboardOptions = KeyboardOptions(imeAction = if (search == null) ImeAction.Done else ImeAction.Search, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSearch = { if (confirmComposition || field.composition == null) search?.invoke() }),
        decorationBox = { field ->
            Row(Modifier.padding(start = 14.dp),verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search,null,Modifier.size(21.dp),tint = if (focused) day.link else palette.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(start = 8.dp,end = if (value.isEmpty()) 12.dp else 0.dp,top = 9.dp,bottom = 9.dp)) {
                    if (value.isEmpty()) Text(hint,style = typography.bodyMedium,color = palette.onSurfaceVariant,
                        maxLines = 1,overflow = TextOverflow.Ellipsis)
                    field()
                }
                if (value.isNotEmpty()) Tool(Icons.Outlined.Cancel,"清空输入") { change(""); focus.requestFocus() }
            }
        })
}

@Composable internal fun PhonePicker(model: CinemaModel) {
    val repos by model.catalog.entries.collectAsState()
    val revision by model.store.revision.collectAsState()
    val sources = remember(repos) { repos.filter { it.sites.isNotEmpty() } }
    val sites = remember(sources) { sources.flatMap { repo -> repo.sites.map { repo to it } }.distinctBy { it.second.hash } }
    var current by rememberSaveable { mutableStateOf(sites.find { it.second.hash == model.selected?.hash }?.first?.id.orEmpty()) }
    var filter by rememberSaveable { mutableStateOf("") }
    val pinned = remember(revision) { model.store.array("pinnedSites").strings() }
    val recent = remember(revision) { if (model.store.flag("private")) emptyList() else model.store.array("recentSites").strings() }
    val matches = remember(sites,current,filter,pinned,recent) {
        val q = filter.trim()
        sites.filter { (repo,site) ->
            if (q.isNotEmpty()) site.name.contains(q,true) || repo.name.contains(q,true)
            else current.isEmpty() || repo.id == current
        }.sortedBy { (_,site) ->
            when (site.hash) {
                in pinned -> pinned.indexOf(site.hash)
                in recent -> pinned.size + recent.indexOf(site.hash)
                else -> Int.MAX_VALUE
            }
        }
    }
    val list = key(current,filter) { rememberLazyListState() }
    CinemaSheet("切换站点",{ model.picker = false }) {
        QuickSearch(filter,"搜索全部仓库与站点",Modifier.fillMaxWidth()) { filter = it }
        if (filter.isBlank() && sources.size > 1) Tags(listOf("全部") + sources.map { it.name },
            sources.indexOfFirst { it.id == current }+1) { current = sources.getOrNull(it-1)?.id.orEmpty() }
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            val repoTitle = if (filter.isBlank()) sources.firstOrNull { it.id == current }?.name else null
            Text(listOfNotNull(repoTitle,"${matches.size} 个站点").joinToString("  ·  "),Modifier.weight(1f),
                maxLines = 1,overflow = TextOverflow.Ellipsis,style = typography.labelMedium,color = palette.onSurfaceVariant)
            TextButton({ model.picker = false; model.go(Screen.Sources) }) {
                Icon(Icons.Outlined.Layers,null,Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text("管理片源")
            }
        }
        FeedList(Modifier.fillMaxWidth().weight(1f,false).heightIn(max = LocalLayout.current.height * .64f),list,tvBack=false,
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (matches.isEmpty()) item { Hint("没有找到站点，试试其他关键词") }
            items(matches,key = { it.second.hash }) { (repo,site) ->
                val active = site.hash == model.selected?.hash
                val pin = site.hash in pinned
                val day = LocalDaylight.current
                Row(Modifier.fillMaxWidth().focusRing().clip(radius)
                    .then(if (active) Modifier.glass(radius,Optic.Card,day.choice) else Modifier)
                    .semantics { selected = active }.clickable(role = Role.RadioButton) { model.chooseSite(site,explicit=true) }
                    .padding(start = 12.dp,top = 9.dp,bottom = 9.dp,end = 5.dp),verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val tint = if (active) day.onChoice else palette.onSurface
                    Icon(if (active) Icons.Outlined.CheckCircle else if (!model.catalog.authorized(site)) Icons.Outlined.VerifiedUser
                        else Icons.Outlined.Movie,null,Modifier.size(24.dp),tint)
                    Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(site.name,style = typography.titleMedium,fontWeight = FontWeight.SemiBold,color = tint,
                            maxLines = 2,overflow = TextOverflow.Ellipsis)
                        val info = when {
                            !model.catalog.authorized(site) && model.catalog.canAutoEnable(site) -> "打开时自动启用"
                            !model.catalog.authorized(site) -> if (site.requiresDirectory) "确认后启用" else "没有可读目录"
                            active -> "使用中"
                            !site.offersSearch -> "仅浏览"
                            site.hash in recent -> "最近使用"
                            else -> "可搜索"
                        }
                        Text(if (current.isEmpty() || filter.isNotBlank()) repo.name + "  ·  " + info else info,
                            style = typography.bodySmall,color = if (active) day.onChoice else palette.onSurfaceVariant,
                            maxLines = 1,overflow = TextOverflow.Ellipsis)
                    }
                    IconButton({
                        val keep = pinned.filter { key -> key != site.hash && sites.any { it.second.hash == key } }
                        model.store.put("pinnedSites",JSONArray(if (pin) keep else listOf(site.hash) + keep))
                    },Modifier.size(48.dp)) { Icon(if (pin) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                        (if (pin) "取消置顶" else "置顶")+site.name,Modifier.size(21.dp),tint = if (active || !pin) tint else day.mark) }
                }
            }
        }
    }
}
