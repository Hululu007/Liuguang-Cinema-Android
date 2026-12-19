package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

internal enum class CatalogLayout(val title: String,val icon: ImageVector) {
    Poster("竖版海报",Icons.Outlined.GridView),
    Wide("横版剧照",Icons.Outlined.ViewAgenda),
    List("详细列表",Icons.AutoMirrored.Outlined.ViewList);
    companion object {
        fun default(site: Site?, tools: Boolean) = when {
            site?.wallpaperDirectory == true -> Wide
            tools -> List
            else -> Poster
        }
        fun saved(store: Vault, hash: String?, fallback: CatalogLayout = Poster) = entries.find { it.name == store.string("catalogLayout."+hash) } ?: fallback
    }
}

@Composable internal fun LayoutSelector(layout: CatalogLayout, onChange: (CatalogLayout) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Tool(layout.icon,"片单布局") { open = true }
        DropdownMenu(open,{ open = false },shape = largeRadius,containerColor = palette.surface) {
            CatalogLayout.entries.forEach { mode ->
                DropdownMenuItem(text = { Text(mode.title) },leadingIcon = { Icon(mode.icon,null) },
                    modifier = Modifier.semantics { selected = layout == mode },
                    trailingIcon = { if (layout == mode) Icon(Icons.Outlined.Check,"当前布局",tint = LocalDaylight.current.mark) },
                    onClick = { open = false; onChange(mode) })
            }
        }
    }
}

@Composable internal fun FilmSummary(model: CinemaModel, film: Film, modifier: Modifier = Modifier,
                                    site: String = "", more: (@Composable () -> Unit)? = null) {
    val revision by model.store.libraryRevision.collectAsState()
    val progress = remember(revision,film.identity) { model.store.resume(film) }
    val compact = LocalLayout.current.small
    val short = LocalLayout.current.width < 310.dp
    Row(modifier.fillMaxWidth().heightIn(min = if(compact) 90.dp else 118.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 13.dp)) {
        Box(Modifier.width(if (short) 55.dp else if(compact) 66.dp else 84.dp).aspectRatio(.715f).clip(radius)) {
            Artwork(film,false,Modifier.fillMaxSize())
            if (progress.duration > 0 && !progress.finished) LinearProgressIndicator(
                progress = { (progress.position.toFloat()/progress.duration).coerceIn(0f,1f) },
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(4.dp),
                color = LocalDaylight.current.indicator,trackColor = ink.copy(.64f))
        }
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(film.name,style = typography.titleMedium,fontWeight = FontWeight.Bold,
                fontFamily = LocalFonts.current.family("poster"),maxLines = 2,overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                ScoreLabel(film.score,false)
                if (film.subtitle.isNotEmpty()) Text(film.subtitle,style = typography.bodySmall,color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
            }
            val continuing = progress.position > 0 && !progress.finished && model.store.flag("resume",true)
            if (continuing) {
                // Keep time visible even for long cloud filenames. The source owns
                // the next line so a site name never straddles the time label.
                val episode = progress.episode.takeUnless { it == film.name }.orEmpty()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (episode.isBlank()) "上次看到" else "上次看到 $episode",
                        Modifier.weight(1f,fill=false),style=typography.bodySmall,color=palette.onSurfaceVariant,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    Text(" · " + formatTime(progress.position),style=typography.bodySmall,
                        color=palette.onSurfaceVariant,maxLines=1)
                }
            }
            val note = when {
                site.isNotEmpty() -> site
                continuing -> ""
                film.actor.isNotBlank() -> film.actor
                else -> film.description
            }
            if (note.isNotBlank()) Text(note,style = typography.bodySmall,color = palette.onSurfaceVariant,
                maxLines = if(compact || continuing) 1 else 2,overflow = TextOverflow.Ellipsis)
        }
        if (more != null) more() else IconButton({ model.open(film,playNow = true) },Modifier.size(48.dp).focusRing(CircleShape)) {
            Box(Modifier.size(39.dp).glass(CircleShape,Optic.Control),contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PlayArrow,"播放" + film.name,Modifier.size(23.dp))
            }
        }
    }
}
