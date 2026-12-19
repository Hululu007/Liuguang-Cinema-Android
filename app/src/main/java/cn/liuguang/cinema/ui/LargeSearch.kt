package cn.liuguang.cinema.ui

import android.view.KeyEvent as NativeKey
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

/** Browsing a search scope never fires a request. Only confirming it changes the query. */
@Composable internal fun SearchScopeRail(
    sites: List<Site>, selectedIndex:Int, width:androidx.compose.ui.unit.Dp, state:LazyListState,
    anchor:FocusRequester, direction:FocusProperties.()->Unit, choose:(String)->Unit
) {
    Column(Modifier.width(width).fillMaxHeight().testTag("search-scopes").padding(bottom=14.dp)
        .clip(largeRadius).glass(largeRadius,Optic.Standard).padding(horizontal=9.dp,vertical=7.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=12.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text("搜索范围",Modifier.weight(1f),style=typography.titleMedium,fontWeight=FontWeight.Bold)
            Text(sites.size.toString(),style=typography.bodyMedium,color=palette.onSurfaceVariant)
        }
        LazyColumn(Modifier.weight(1f).focusGroup(),state,contentPadding=PaddingValues(6.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            items(sites.size+1,key={ sites.getOrNull(it-1)?.hash ?: "all" }) { index ->
                val site = sites.getOrNull(index-1)
                val chosen = index==selectedIndex
                Row(Modifier.focusProperties(direction).then(if(chosen) Modifier.focusRequester(anchor) else Modifier)
                    .fillMaxWidth().heightIn(min=50.dp).testTag("search-site-$index")
                    .focusRing(controlRadius).clip(controlRadius)
                    .then(if (chosen) Modifier.selectedPill(controlRadius) else Modifier)
                    .semantics { selected=chosen }
                    .clickable(role=Role.RadioButton) { choose(site?.hash.orEmpty()) }.padding(10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(chosen) Icon(Icons.Outlined.Check,null,Modifier.size(19.dp),tint=palette.secondary)
                    Text(site?.name ?: "全部站点",Modifier.weight(1f),style=typography.titleSmall,
                        fontWeight=if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines=2,overflow=TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable internal fun TvSearchHit(model:CinemaModel,group:SearchGroup,modifier:Modifier=Modifier,feature:Boolean=false) {
    val film = group.film
    val many = group.choices.size>1
    val origin = model.catalog.find(film.site)?.name.orEmpty()
    var sources by remember(film.identity) { mutableStateOf(false) }
    val open = { model.open(film) }
    Column(modifier.testTag("tv-search-result").tvConfirm(many,film.identity,open) { sources=true }
        .onPreviewKeyEvent { event ->
            val native=event.nativeKeyEvent
            when (native.keyCode) {
                NativeKey.KEYCODE_MENU -> if (!many) false else {
                    if (event.type==KeyEventType.KeyUp && !native.isCanceled) sources=true
                    true
                }
                NativeKey.KEYCODE_MEDIA_PLAY,NativeKey.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (event.type==KeyEventType.KeyUp && !native.isCanceled) model.open(film,playNow=true)
                    true
                }
                else -> false
            }
        }.focusRing(radius,Optic.Card).clip(radius).glass(radius,Optic.Card)
        .clickable(role=Role.Button,onClickLabel="打开详情",onClick=open)) {
        if (feature) TvMatch(film,origin,group.choices.size)
        else CompactResult(group,origin)
    }
    if (sources && many) SearchChoices(model,group) { sources=false }
}

@Composable private fun TvMatch(film:Film,origin:String,count:Int) {
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min=190.dp)) {
        val compact = maxWidth / LocalDensity.current.fontScale < 470.dp
        val artworkWidth = if (compact) .4f else .45f
        Row(Modifier.matchParentSize()) {
            Box(Modifier.fillMaxWidth(artworkWidth).fillMaxHeight()) {
                Artwork(film,true,Modifier.matchParentSize(),edge=true,alignment=BiasAlignment(0f,-.28f))
            }
        }
        Row(Modifier.fillMaxWidth().align(Alignment.Center)) {
            Spacer(Modifier.fillMaxWidth(artworkWidth))
            Column(Modifier.padding(if(compact) 13.dp else 17.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                MatchHeading(film,Modifier.fillMaxWidth(),false)
                val note=film.actor.ifBlank { film.description }
                if(note.isNotBlank()) Text(note,style=typography.bodyMedium,color=palette.onSurfaceVariant,
                    maxLines=2,overflow=TextOverflow.Ellipsis)
                val source = when {
                    count <= 1 -> origin
                    compact -> "菜单选源 · $count 个"
                    else -> "$count 个源  ·  菜单键选源"
                }
                Text(source,
                    Modifier.testTag("tv-source-hint").glass(glassPill,Optic.Control).padding(horizontal=13.dp,vertical=7.dp),
                    style=typography.labelLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable private fun CompactResult(group:SearchGroup,origin:String) {
        val film=group.film
        val many=group.choices.size>1
        Box(Modifier.fillMaxWidth().aspectRatio(1.76f).clip(radius)) {
            Artwork(film,true,Modifier.matchParentSize())
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                listOf(Color.Transparent,Color.Transparent,ink.copy(.9f)))))
            Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal=12.dp,vertical=7.dp),
                horizontalArrangement=Arrangement.spacedBy(7.dp),verticalAlignment=Alignment.CenterVertically) {
                if (film.year.isNotBlank()) Text(film.year,color=pearl,style=typography.labelMedium,maxLines=1)
                Spacer(Modifier.weight(1f))
                if (many) Text("${group.choices.size} 个源",color=pearl,style=typography.labelLarge)
            }
        }
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(film.name,style=typography.titleMedium,fontWeight=FontWeight.Bold,maxLines=2,overflow=TextOverflow.Ellipsis)
            Text(if(many) "菜单键选源" else origin,style=typography.bodySmall,color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
}

@Composable internal fun SearchChoices(model:CinemaModel,group:SearchGroup,close:()->Unit) {
    val tv=LocalLayout.current.tv
    val labels=rememberSourceLabels(model,group.choices)
    CinemaSheet(group.film.name,close) {
        val first = remember { FocusRequester() }
        if (tv) TvInitialFocus(first)
        LazyColumn(Modifier.fillMaxWidth().weight(1f,false).testTag("search-choices"),contentPadding=PaddingValues(5.dp)) {
            itemsIndexed(group.choices,key={_,it->it.identity}) { index,choice ->
                Box(if(index==0) Modifier.focusRequester(first) else Modifier) {
                    val label=labels.getValue(choice.identity)
                    Entry(label.name,label.description,Icons.Outlined.Movie) {
                        close()
                        model.open(choice)
                    }
                }
            }
        }
    }
}
