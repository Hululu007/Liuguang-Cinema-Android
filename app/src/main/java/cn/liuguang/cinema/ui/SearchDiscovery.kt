package cn.liuguang.cinema.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class DiscoveryRows(val titles: List<DiscoveryTitle>,val retry: (() -> Unit)? = null)

@Composable internal fun discoveryRows(
    model: CinemaModel, term: String, edited: Boolean, popular: Boolean, suggest: Boolean
): DiscoveryRows {
    val store=model.store
    val discovery=model.discovery
    var retry by remember(discovery,popular) { mutableIntStateOf(0) }
    val list = if (popular) key(retry) {
        val rows by produceState<List<DiscoveryTitle>?>(null,discovery) {
            value=discovery.popular(retry > 0) { store.flag(FilmDiscovery.POPULAR) && !store.flag("private") }
        }
        rows
    } else null
    val revision by store.revision.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val library = if (suggest && edited && term.isNotBlank()) key(revision) {
        val saved by produceState<List<Film>>(emptyList(),store) {
            value=withContext(Dispatchers.Default) {
                if (store.flag("private")) emptyList() else store.bookmarked("history") + store.bookmarked("favorites")
            }
        }
        saved
    } else emptyList()
    val scope = model.searchScope
    val hints=if(suggest && edited && term.isNotBlank()) key(term,scope,model.searchSubset,revision,generation,library) {
        val names by produceState<List<String>>(emptyList()) {
            value=model.instantPredictions(term,scope,library=library)
            delay(320)
            model.streamPredictions(term,scope,library) { value=it }
        }
        names.map { DiscoveryTitle(it,"","",it) }
    } else emptyList()
    return remember(list,term,hints) {
        val titles = (hints+list.orEmpty().filter { term.isBlank() || it.title.contains(term,true) })
            .distinctBy { it.id }.distinctBy { it.title }.take(if(term.isBlank()) 12 else 6)
        DiscoveryRows(titles,if (term.isBlank() && list?.isEmpty() == true) ({ retry++ }) else null)
    }
}

@Composable internal fun DiscoveryShelf(rows: List<DiscoveryTitle>,popular: Boolean,submit: (String)->Unit) {
    val tv=LocalLayout.current.tv
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(if(popular) "豆瓣热门电影" else "搜索建议",style=typography.titleMedium,fontWeight=FontWeight.Bold)
        LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(2.dp)) {
            itemsIndexed(rows,key={ _,row->row.id }) { index,row ->
                Row(Modifier.widthIn(max=if(tv) 320.dp else 236.dp).heightIn(min=if(tv) 54.dp else 48.dp)
                    .focusRing(radius).clip(radius).glass(radius,Optic.Control)
                    .clickable(role=Role.Button,onClickLabel="在片源中搜索") { submit(row.title) }
                    .padding(horizontal=13.dp,vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                    if(popular) Text((index+1).toString().padStart(2,'0'),color=palette.primary,
                        style=typography.labelLarge,fontWeight=FontWeight.Bold)
                    Text(row.title,Modifier.weight(1f,fill=false),style=typography.bodyMedium,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    val note=if(popular) row.rating else row.year
                    if(note.isNotBlank()) Text(note,color=palette.onSurfaceVariant,style=typography.labelMedium)
                }
            }
        }
    }
}

@Composable internal fun DoubanLink(model: CinemaModel, film: Film) {
    val name=film.name.trim()
    val privateMode by produceState(model.store.flag("private"),model) {
        model.store.revision.collect { value=model.store.flag("private") }
    }
    if (privateMode || model.catalog.find(film.site)==null || name.length !in 1..80 ||
        name.any(Char::isISOControl) || name.contains("://") || name.startsWith("magnet:",true)) return
    val context=LocalContext.current
    val tv=LocalLayout.current.tv
    var qr by remember(name) { mutableStateOf(false) }
    val url=remember(name) { FilmDiscovery.searchPage(name) }
    TextButton({
        if(!model.store.flag("private")) {
            if(tv) qr=!qr else launchBrowser(context,model,url)
        }
    },modifier=Modifier.focusRing(glassPill)) {
        Icon(if(tv) Icons.Outlined.QrCode else Icons.AutoMirrored.Outlined.OpenInNew,null,Modifier.size(18.dp))
        Spacer(Modifier.width(7.dp))
        Text(if(qr) "收起二维码" else if(tv) "扫码在豆瓣查片名" else "在豆瓣搜索片名")
    }
    if(qr && tv) QrImage(url,"豆瓣搜索二维码")
}
