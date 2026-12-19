package cn.liuguang.cinema.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlin.math.abs

@Composable internal fun StageShade(modifier: Modifier = Modifier) {
    val shade = Color(0xff060f17)
    Box(modifier.background(Brush.verticalGradient(
        0f to shade.copy(alpha = .44f), .20f to shade.copy(alpha = .18f), .40f to Color.Transparent,
        .64f to shade.copy(alpha = .16f), .82f to shade.copy(alpha = .46f),
        .94f to shade.copy(alpha = .72f), 1f to shade.copy(alpha = .84f))))
}

/** Expose the real page underneath the artwork. The same canvas (including any
 * daylight highlight or scroll offset) remains visible to the bottom of the list. */
internal object StageCutout : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val r = minOf(with(density) { 24.dp.toPx() },size.height,size.width*.5f)
        if (r <= 0f) return Outline.Rectangle(Rect(0f,0f,size.width,size.height))
        val w = size.width
        val h = size.height
        return Outline.Generic(Path().apply {
            moveTo(0f,0f)
            lineTo(w,0f)
            lineTo(w,h)
            arcTo(Rect(w-2*r,h-r,w,h+r),0f,-90f,false)
            lineTo(r,h-r)
            arcTo(Rect(0f,h-r,2*r,h+r),270f,-90f,false)
            close()
        })
    }
}

internal fun Modifier.stageEdge(enabled: Boolean = true): Modifier =
    if (enabled) clip(StageCutout) else this

@Composable internal fun ScoreLabel(value: String, luminous: Boolean) {
    if (value.toFloatOrNull()?.let { it in .1f..10f } != true) return
    val shade = if (luminous) Color(0xffffd38c) else palette.tertiary
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(Icons.Filled.Star,"评分",Modifier.size(14.dp),tint = shade)
        Text(value, color = shade, style = typography.labelMedium, fontWeight = FontWeight.Bold,
            fontFamily = LocalFonts.current.family("time"))
    }
}

@Composable private fun PosterFeature(model: CinemaModel,film: Film, scrollPx: () -> Float) {
    val revision by model.store.libraryRevision.collectAsState()
    val saved = remember(revision,film.identity) { model.store.savedFilms("favorites").contains(film.identity) }
    val resume = remember(revision,film.identity) { model.store.resume(film) }
    val continuing = !resume.finished && resume.position > 0 && model.store.flag("resume",true)
    val metadata = film.target(model.catalog.find(film.site)) == CatalogTarget.Title
    val dynamic = LocalGlass.current.dynamic
    Box(Modifier.fillMaxSize().clipToBounds().background(ink).filmAction("查看详情") { model.open(film) }) {
        Artwork(film,true,Modifier.fillMaxSize().graphicsLayer {
            if (dynamic) {
                translationY = scrollPx()*.24f
                scaleX = 1f + (translationY/size.height.coerceAtLeast(1f))*.14f
                scaleY = scaleX
            }
        }, edge = true)
        StageShade(Modifier.fillMaxSize())
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 52.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(film.name,style = typography.headlineLarge,color = pearl,maxLines = 2,overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Bold)
            if (film.subtitle.isNotBlank() || film.score.toDoubleOrNull()?.let { it > 0 } == true) Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),verticalAlignment = Alignment.CenterVertically) {
                if (continuing) Icon(Icons.Outlined.History,null,Modifier.size(17.dp),tint = pearl)
                else ScoreLabel(film.score,true)
                val mark = listOf(resume.episode.takeUnless { it == film.name }.orEmpty(),formatTime(resume.position)).filter(String::isNotBlank).joinToString("  ·  ")
                Text(if (continuing) "上次看到  $mark" else film.subtitle,style = typography.bodySmall,color = Color.White.copy(.92f), maxLines = 1,overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(1.dp))
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                CinemaButton(if (metadata) "查看详情" else if (continuing) "继续观看" else "立即播放",
                    if (metadata) Icons.Outlined.Info else Icons.Filled.PlayArrow,
                    Modifier.widthIn(max = 162.dp)) { model.open(film,playNow = !metadata) }
                LensButton(if (saved) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                    if (saved) "取消收藏" else "收藏",saved) { model.store.toggleFavorite(film) }
            }
        }
    }
}

@Composable internal fun Spotlight(model: CinemaModel, films: List<Film>, modifier: Modifier, scrollPx: () -> Float = { 0f }) {
    val layout = LocalLayout.current
    val state = rememberPagerState(pageCount = { films.size })
    val dynamic = LocalGlass.current.dynamic
    Box(modifier.stageEdge(!layout.tablet)) {
        HorizontalPager(state,Modifier.fillMaxSize(),key = { films[it].identity }) { index ->
            Box(Modifier.fillMaxSize().graphicsLayer {
                if (dynamic) {
                    val distance = abs(state.getOffsetDistanceInPages(index)).coerceIn(0f,1f)
                    alpha = 1f - .22f * distance
                    scaleX = 1f + .04f * distance
                    scaleY = scaleX
                }
            }) { PosterFeature(model,films[index],scrollPx) }
        }
        val condensed = layout.tablet || layout.width < 351.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        if (films.size > 1) Row(Modifier.align(Alignment.BottomEnd).padding(end = 20.dp,bottom = if (condensed) 27.dp else 56.dp)
            .semantics { contentDescription = "推荐 ${state.currentPage + 1} / ${films.size}" },
            horizontalArrangement = Arrangement.spacedBy(5.dp),verticalAlignment = Alignment.CenterVertically) {
            repeat(films.size) { index ->
                val active = index == state.currentPage
                val width by animateDpAsState(if (active) 17.dp else 5.dp,tween(if(layout.reduce) 0 else 180,easing = glide),label = "焦点图位置")
                Box(Modifier.size(width,5.dp).background(if (active) pearl else Color.White.copy(.46f),CircleShape))
            }
        }
    }
}

@Composable internal fun HomeSection(title: String, trailing: String = "", more: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style = typography.titleLarge,fontWeight = FontWeight.Bold)
        if (more != null) Row(Modifier.heightIn(min = 48.dp).focusRing().clip(radius).clickable(role = Role.Button,onClick = more),
            verticalAlignment = Alignment.CenterVertically) {
            Text(trailing,style = typography.labelMedium,color = palette.onSurfaceVariant)
            Icon(Icons.Outlined.ChevronRight,null,Modifier.size(18.dp),tint = palette.onSurfaceVariant)
        } else if (trailing.isNotEmpty()) Text(trailing,style = typography.bodySmall,color = palette.onSurfaceVariant)
    }
}

@Composable internal fun ResumeRail(model: CinemaModel, films: List<Film>) {
    val revision by model.store.libraryRevision.collectAsState()
    Column {
        HomeSection("继续观看","全部") { model.go(Screen.History) }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(films,key = { it.identity }) { film ->
                val progress = remember(revision,film) { model.store.resume(film) }
                Column(Modifier.width(180.dp).focusRing(radius,Optic.Card).clip(radius).filmAction("继续观看") { model.open(film,playNow = true) }) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1.73f).clip(radius)) {
                        Artwork(film,true,Modifier.fillMaxSize())
                        Box(Modifier.matchParentSize().background(Brush.verticalGradient(.35f to Color.Transparent,1f to Color.Black.copy(.84f))))
                        Row(Modifier.align(Alignment.BottomStart).padding(8.dp),verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.PlayArrow,null,tint = pearl,modifier = Modifier.size(19.dp))
                            Text(if (progress.finished) "已看完" else listOf(progress.episode.takeIf { it != film.name }.orEmpty(),
                                formatTime(progress.position)).filter(String::isNotBlank).joinToString("  "),
                                style = typography.labelSmall, maxLines = 1,overflow = TextOverflow.Ellipsis,color = Color.White)
                        }
                        if (progress.duration > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color.White.copy(.24f))) {
                            Box(Modifier.fillMaxWidth(progress.progress).fillMaxHeight().background(signal))
                        }
                    }
                    Text(film.name,Modifier.padding(top = 7.dp),style = typography.titleSmall, fontFamily = LocalFonts.current.family("poster"),
                        maxLines = 1,overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable private fun DirectoryTile(film: Film, target: CatalogTarget, row: Boolean, modifier: Modifier) {
    val icon = if (target == CatalogTarget.Folder) Icons.Outlined.Folder else Icons.Outlined.Tune
    @Composable fun artwork() {
        val size = if (row) 46.dp else 52.dp
        Box(Modifier.size(size).clip(radius).background(palette.primary.copy(alpha=.08f)),contentAlignment=Alignment.Center) {
            if (film.directoryIcon != null || film.picture.isNotBlank() || film.wide.isNotBlank()) {
                Artwork(film,false,Modifier.fillMaxSize())
            } else Icon(icon,null,Modifier.size(25.dp),tint=palette.primary)
        }
    }
    val base = modifier.fillMaxWidth().glass(radius,Optic.Card)
    if (row) {
        Row(base.heightIn(min=72.dp).padding(horizontal=13.dp,vertical=12.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(13.dp)) {
            artwork()
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(film.name,style=typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                if (film.remark.isNotBlank() && film.remark != film.name)
                    Text(film.remark,style=typography.bodyMedium,color=palette.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
            }
            Icon(Icons.Outlined.ChevronRight,null,tint=palette.onSurfaceVariant)
        }
    } else {
        Column(base.padding(horizontal=6.dp,vertical=14.dp),horizontalAlignment=Alignment.CenterHorizontally,
            verticalArrangement=Arrangement.spacedBy(9.dp)) {
            artwork()
            Text(film.name,style=typography.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis,
                textAlign=androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@Composable internal fun CatalogPoster(model: CinemaModel, film: Film, modifier: Modifier = Modifier,
                                       layout: CatalogLayout = CatalogLayout.Poster, wideRatio: Float? = null) {
    val target = film.target(model.catalog.find(film.site))
    if (target.tool) {
        val tap = modifier.focusRing(radius,Optic.Card).clip(radius).filmAction(target.label) { model.open(film) }
        if (target == CatalogTarget.Wallpaper) {
            Column(tap) {
                Artwork(film,true,Modifier.fillMaxWidth().aspectRatio(if (layout==CatalogLayout.Poster) .76f else 1.68f))
                Text(film.name,Modifier.padding(top=7.dp),style=typography.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
            }
        } else DirectoryTile(film,target,layout==CatalogLayout.List,tap)
        return
    }
    var options by remember(film.identity) { mutableStateOf(false) }
    val cell = modifier.focusRing(radius,Optic.Card).clip(radius)
        .filmAction(longClick = { options = true }) { model.open(film) }
    val wide = layout == CatalogLayout.Wide
    if (layout == CatalogLayout.List) FilmSummary(model,film,cell)
    else Column(cell) {
        Box(Modifier.fillMaxWidth().aspectRatio(if(wide) wideRatio ?: 1.68f else .694f).clip(radius)) {
            Artwork(film,wide,Modifier.fillMaxSize())
            if (film.score.toFloatOrNull()?.let { it in .1f..10f } == true) Box(Modifier.align(Alignment.TopStart)
                .padding(6.dp).glass(RoundedCornerShape(7.dp),Optic.Cinema).padding(horizontal = 5.dp,vertical = 1.dp)) {
                ScoreLabel(film.score,true)
            }
            if (film.remark.isNotBlank()) Box(Modifier.align(Alignment.BottomEnd).fillMaxWidth().background(
                Brush.verticalGradient(listOf(Color.Transparent,Color.Black.copy(.73f)))).padding(start = 6.dp,end = 7.dp,bottom = 6.dp,top = 15.dp)) {
                Text(film.remark,Modifier.align(Alignment.CenterEnd),style = typography.labelSmall, color = Color.White,
                    maxLines = 1,overflow = TextOverflow.Ellipsis)
            }
        }
        Text(film.name,Modifier.padding(top = 7.dp),style = typography.titleSmall, fontFamily = LocalFonts.current.family("poster"),
            maxLines = if (wide && wideRatio!=null) 1 else 2,overflow = TextOverflow.Ellipsis)
    }
    if (options) Form(film.name,{ options = false }) {
        val saved = model.store.savedFilms("favorites").contains(film.identity)
        Entry(target.label,film.subtitle,if (target==CatalogTarget.Title) Icons.Outlined.Info else Icons.Filled.PlayArrow) {
            options = false
            model.open(film,playNow = target==CatalogTarget.Video)
        }
        Entry(if (saved) "取消收藏" else "收藏","媒体库",Icons.Outlined.BookmarkBorder) { options = false; model.store.toggleFavorite(film) }
        Entry("搜索其他片源","",Icons.Outlined.Search) { options = false; model.searchFor(film.name,"") }
    }
}
