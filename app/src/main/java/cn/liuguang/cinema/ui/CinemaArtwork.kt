package cn.liuguang.cinema.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val LocalCollection = staticCompositionLocalOf<ImageBitmap?> { null }

/** The channel page shares a single decoded contact sheet across all shelves. No
 * per-card bitmap allocations, file paths from widgets, or network requests. */
@Composable internal fun CinemaIllustrations(enabled: Boolean, content:@Composable () -> Unit) {
    val assets = LocalContext.current.assets
    val sheet by produceState<ImageBitmap?>(null,assets,enabled) {
        value = if (!enabled) null else withContext(Dispatchers.IO) {
            assets.open("cinema/Collection.jpg").use { input ->
                BitmapFactory.decodeStream(input)?.asImageBitmap()
            }
        }
    }
    CompositionLocalProvider(LocalCollection provides sheet,content=content)
}

@Composable internal fun CinemaArtwork(index:Int, wide:Boolean, modifier:Modifier, alignment:Alignment) {
    if (index==0 && wide) {
        AsyncImage("file:///android_asset/cinema/Spotlight.jpg",null,modifier,contentScale=ContentScale.Crop,alignment=alignment)
        return
    }
    val sheet = LocalCollection.current ?: return
    val tile = remember(index,sheet) {
        val edge = sheet.width / 3
        val inset = 4
        BitmapPainter(sheet,IntOffset(index % 3 * edge + inset,index / 3 * edge + inset),
            IntSize(edge-2*inset,edge-2*inset))
    }
    Image(tile,null,modifier,alignment=alignment,contentScale=ContentScale.Crop)
}
