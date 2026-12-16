package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*

/** Use only the fields returned by search. Never resolve a URL while the user is browsing. */
@Composable internal fun SingleSearchHit(model:CinemaModel, group:SearchGroup) {
    // A slow reply must not make the default source depend on network timing.
    // Prefer the open catalogue among providers that already returned a series.
    val active = model.selected?.hash
    val sources = remember(group,active) {
        group.choices.sortedWith(compareByDescending<Film> { it.lines.any { line -> line.episodes.size>1 } }
            .thenByDescending { it.site==active }.thenBy { model.catalog.find(it.site)?.name.orEmpty() }.thenBy { it.identity })
    }
    val film = sources.first()
    var all by remember(film.identity) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("single-match").clip(largeRadius)
        .glass(largeRadius,Optic.Card)) {
        val twoPanes = maxWidth>=610.dp
        val width = (maxWidth*.44f).coerceAtMost(480.dp)
        val compact = maxWidth<300.dp || LocalLayout.current.small
        val pad = if(twoPanes) 22.dp else if(compact) 10.dp else 14.dp
        if (twoPanes) {
            Row(Modifier.matchParentSize()) {
                Box(Modifier.width(width).fillMaxHeight()) {
                    Artwork(film,true,Modifier.matchParentSize(),edge=true)
                    Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                        listOf(Color.Transparent,Color.Transparent,ink.copy(.62f)))))
                }
            }
        }
        Column(Modifier.fillMaxWidth().then(if (twoPanes) Modifier.heightIn(min=254.dp) else Modifier)) {
            if (!twoPanes) {
                val short=Modifier.heightIn(min=(122f*LocalDensity.current.fontScale.coerceIn(1f,1.6f)).dp)
                Box(Modifier.fillMaxWidth().then(if(compact) short else Modifier.aspectRatio(2f)).focusRing(radius)
                    .clickable(role=Role.Button,onClickLabel="查看详情") { model.open(film) }) {
                    Artwork(film,true,Modifier.matchParentSize(),edge=true,alignment=BiasAlignment(0f,-.48f))
                    Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                        listOf(ink.copy(.02f),ink.copy(.30f),ink.copy(.95f)))))
                    MatchHeading(film,Modifier.align(Alignment.BottomStart).padding(pad),true,compact)
                }
            }
            Column(Modifier.fillMaxWidth().padding(start=if(twoPanes) width+pad else pad,end=pad,
                top=if(twoPanes) pad else 10.dp,bottom=pad),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if (twoPanes) MatchHeading(film,Modifier.fillMaxWidth(),false)
                val note = film.description.ifBlank { film.actor }
                if (!compact && note.isNotBlank()) Text(note,style=typography.bodyMedium,color=palette.onSurfaceVariant,
                    maxLines=if(twoPanes) 3 else 2,overflow=TextOverflow.Ellipsis)
                if (sources.size>3) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Text("选择片源",style=typography.titleSmall,modifier=Modifier.weight(1f))
                        TextButton({ all=true }) { Text("全部 ${sources.size} 个源") }
                    }
                }
                Column(Modifier.fillMaxWidth().testTag("direct-sources"),verticalArrangement=Arrangement.spacedBy(7.dp)) {
                    sources.take(3).forEach { source ->
                        key(source.identity) { MatchSource(model,source) }
                    }
                }
            }
        }
        if (twoPanes) {
            Row(Modifier.matchParentSize()) {
                Box(Modifier.width(width).fillMaxHeight().focusRing(radius)
                    .clickable(role=Role.Button,onClickLabel="查看${film.name}详情") { model.open(film) }) {
                    Text("影片详情",Modifier.align(Alignment.BottomStart).padding(pad)
                        .glass(glassPill,Optic.Cinema,ink.copy(.45f)).padding(horizontal=15.dp,vertical=8.dp),
                        style=typography.labelLarge,color=pearl)
                }
            }
        }
    }
    if (all) SearchChoices(model,SearchGroup(film,sources)) { all=false }
}

@Composable internal fun MatchHeading(film:Film,modifier:Modifier,overArt:Boolean,compact:Boolean=false) {
    Column(modifier,verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Text(film.name,style=if(compact) typography.titleLarge else typography.headlineSmall,fontFamily=LocalFonts.current.family("poster"),
            fontWeight=FontWeight.Bold,color=if(overArt) pearl else palette.onSurface,maxLines=2,overflow=TextOverflow.Ellipsis)
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            ScoreLabel(film.score,overArt)
            if (film.subtitle.isNotEmpty()) Text(film.subtitle,style=if(compact) typography.bodySmall else typography.bodyMedium,
                color=if(overArt) pearl.copy(.94f) else palette.onSurfaceVariant,maxLines=if(compact) 2 else 1,overflow=TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun MatchSource(model:CinemaModel,film:Film) {
    val name = model.catalog.find(film.site)?.name.orEmpty().ifBlank { "影片详情" }
    val saved = model.store.resume(film)
    val episodes = film.lines.maxOfOrNull { it.episodes.size } ?: 0
    val note = when {
        saved.position>0 && !saved.finished && model.store.flag("resume",true) -> "上次看到 "+formatTime(saved.position)
        episodes>1 -> listOfNotNull(if(film.lines.size>1) "${film.lines.size} 条线路" else null,
            "$episodes 集").joinToString("  ·  ")
        film.remark.isNotBlank() -> film.remark
        else -> ""
    }
    val day=LocalDaylight.current
    Row(Modifier.fillMaxWidth().clip(controlRadius).glass(controlRadius,Optic.Control),
        verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min=59.dp).focusRing(controlRadius)
            .clickable(role=Role.Button,onClickLabel="查看详情") { model.open(film) }
            .padding(start=13.dp,end=6.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                Text(name,style=typography.titleSmall,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                if (note.isNotEmpty()) Text(note,style=typography.bodySmall,color=palette.onSurfaceVariant,
                    maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight,null,Modifier.size(19.dp),tint=palette.onSurfaceVariant)
        }
        IconButton({ model.open(film,playNow=true) },Modifier.padding(end=5.dp).size(50.dp).focusRing(glassPill)) {
            Box(Modifier.size(37.dp).glass(glassPill,Optic.Cinema,day.action),contentAlignment=Alignment.Center) {
                Icon(Icons.Filled.PlayArrow,"播放 · $name",Modifier.size(23.dp),tint=day.onAction)
            }
        }
    }
}
