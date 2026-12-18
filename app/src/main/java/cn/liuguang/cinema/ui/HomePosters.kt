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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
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

@Composable internal fun StageEdge(modifier: Modifier = Modifier) {
    val layout = LocalLayout.current
    val sky = LocalDaylight.current
    val target = sky.surfaceAt(.35f)
    if (LocalGlass.current.light) {
        val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        Box(modifier.fillMaxWidth().height(26.dp).clip(shape)
            .background(Brush.verticalGradient(listOf(sky.surfaceAt(.26f).copy(alpha = .94f), target)))
            .drawWithContent {
                drawContent()
                val stroke = .8.dp.toPx()
                drawLine(Color.White.copy(alpha = .80f), Offset(0f, stroke / 2f),
                    Offset(size.width, stroke / 2f), strokeWidth = stroke)
            })
    } else Box(modifier.fillMaxWidth().height(if (layout.tv) 30.dp else 44.dp)
        .background(Brush.verticalGradient(
            0f to target.copy(alpha = 0f), .30f to target.copy(alpha = .05f),
            .55f to target.copy(alpha = .16f), .78f to target.copy(alpha = .46f),
            .92f to target.copy(alpha = .80f), 1f to target)))
}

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
    val revision by model.store.revision.collectAsState()
    val saved = remember(revision,film.identity) { model.store.array("favorites").objects().any { it.text("identity") == film.identity } }
    val resume = remember(revision,film.identity) { model.store.resume(film) }
    val continuing = !resume.finished && resume.position > 0 && model.store.flag("resume",true)
    val dynamic = LocalGlass.current.dynamic
    Box(Modifier.fillMaxSize().clipToBounds().background(ink).clickable(role = Role.Button,onClickLabel = "查看详情") { model.open(film) }) {
        Artwork(film,true,Modifier.fillMaxSize().coverFlight(film).graphicsLayer {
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
                CinemaButton(if (continuing) "继续观看" else "立即播放",Icons.Filled.PlayArrow,
                    Modifier.widthIn(max = 162.dp)) { model.open(film,playNow = true) }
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
    Box(modifier) {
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
        if (!layout.tablet) StageEdge(Modifier.align(Alignment.BottomCenter))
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
    val revision by model.store.revision.collectAsState()
    Column {
        HomeSection("继续观看","全部") { model.libraryTab = 0; model.go(Screen.Library) }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(films,key = { it.identity }) { film ->
                val progress = remember(revision,film) { model.store.resume(film) }
                Column(Modifier.width(180.dp).focusRing(radius,Optic.Card).clip(radius).clickable { model.open(film,playNow = true) }) {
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

@Composable internal fun CatalogPoster(model: CinemaModel, film: Film, modifier: Modifier = Modifier, layout: CatalogLayout = CatalogLayout.Poster) {
    var options by remember(film.identity) { mutableStateOf(false) }
    val cell = modifier.focusRing(radius,Optic.Card).clip(radius).combinedClickable(
        role = Role.Button,onClickLabel = "打开详情",onLongClickLabel = "更多操作",onLongClick = { options = true },
        onClick = { model.open(film) })
    val wide = layout == CatalogLayout.Wide
    if (layout == CatalogLayout.List) FilmSummary(model,film,cell)
    else Column(cell) {
        Box(Modifier.fillMaxWidth().aspectRatio(if(wide) 1.68f else .694f).coverFlight(film).clip(radius)) {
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
            maxLines = 2,overflow = TextOverflow.Ellipsis)
    }
    if (options) Form(film.name,{ options = false }) {
        val saved = model.store.array("favorites").objects().any { it.text("identity") == film.identity }
        Entry("播放",film.subtitle,Icons.Filled.PlayArrow) { options = false; model.open(film,playNow = true) }
        Entry(if (saved) "取消收藏" else "收藏","媒体库",Icons.Outlined.BookmarkBorder) { options = false; model.store.toggleFavorite(film) }
        Entry("搜索其他片源","",Icons.Outlined.Search) { options = false; model.searchFor(film.name,"") }
    }
}
