package cn.liuguang.cinema.ui

import android.net.Uri
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.LocalFiles
import cn.liuguang.cinema.data.RoomWallpaper
import androidx.compose.foundation.Image
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PHOTO = "room.photo"

@Composable internal fun RoomPhoto(model: CinemaModel, modifier: Modifier) {
    val context = LocalContext.current
    val revision by model.store.revision.collectAsState()
    val current = remember(revision) { model.store.string(PHOTO) }
    Crossfade(current,modifier,tween(if (LocalLayout.current.reduce) 0 else 360),label = "放映室背景") { photo ->
        val uri = remember(photo) { RoomWallpaper.file(context.noBackupFilesDir,photo) ?: photo.toUri().providerItem() }
        if (uri != null) AsyncImage(
            model = remember(context,uri) {
                ImageRequest.Builder(context).data(uri).diskCachePolicy(CachePolicy.DISABLED)
                    .memoryCachePolicy(CachePolicy.DISABLED).size(1440,960).build()
            },
            contentDescription = null,contentScale = ContentScale.Crop,modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable internal fun PhotoChoice(model: CinemaModel) {
    val resolver = LocalContext.current.contentResolver
    var showing by remember { mutableStateOf(false) }
    val revision by model.store.revision.collectAsState()
    val photo = remember(revision) { model.store.string(PHOTO) }
    fun select(raw: Uri?) {
        val uri = raw.providerItem() ?: return
        model.work {
            val readable = withContext(Dispatchers.IO) {
                resolver.getType(uri)?.startsWith("image/") == true &&
                    resolver.openInputStream(uri)?.use { it.read() >= 0 } == true &&
                    LocalFiles.remember(resolver,uri)
            }
            if (readable) {
                model.replaceRoomPhoto(uri.toString())
            } else model.alert("无法保留这张照片的读取权限，请换一张本机照片")
        }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(),{ select(it) })
    val files = rememberLauncherForActivityResult(ReadDocument(persist = true),{ select(it) })
    LensButton(Icons.Outlined.AddPhotoAlternate,"放映室背景") { showing = true }
    if (showing) Form("放映室背景",{ showing = false }) {
        Text("只在这台设备的「我的」页显示。可选用本机照片或壁纸库图片。",style = typography.bodyMedium,color = palette.onSurfaceVariant)
        Action(if (photo.isEmpty()) "选择照片" else "更换照片",Icons.Outlined.PhotoLibrary,true,modifier = Modifier.fillMaxWidth()) {
            showing = false
            runCatching { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                .onFailure { runCatching { files.launch(arrayOf("image/*")) }.onFailure { model.alert("没有可用的照片选择器") } }
        }
        if (photo.isNotEmpty()) Action("恢复主题插画",Icons.Outlined.Restore,modifier = Modifier.fillMaxWidth()) {
            showing = false
            model.replaceRoomPhoto(null)
        }
        Spacer(Modifier.height(4.dp))
    }
}

private fun CinemaModel.replaceRoomPhoto(photo: String?) {
    val old = store.string(PHOTO)
    if (photo == old) return
    store.put(PHOTO,photo)
    if (old.isBlank()) return
    val app = getApplication<android.app.Application>()
    work {
        withContext(Dispatchers.IO) {
            val previous = RoomWallpaper.file(app.noBackupFilesDir,old)
            if (previous != null) previous.delete()
            else if (old.toUri().providerItem() != null && store.string(PHOTO) != old)
                LocalFiles.forget(app.contentResolver,old)
        }
    }
}

@Composable internal fun WallpaperPreview(model: CinemaModel, film: Film) {
    val context = LocalContext.current.applicationContext
    var image by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var error by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    fun dismiss() { if (model.wallpaper === film) model.wallpaper = null }
    LaunchedEffect(film,attempt) {
        error = false
        try { image = RoomWallpaper.preview(film) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
    }
    Form("壁纸预览",::dismiss) {
        val preview = image
        Box(Modifier.fillMaxWidth().aspectRatio(1.55f).clip(largeRadius),contentAlignment=Alignment.Center) {
            if (preview != null)
                Image(preview.asImageBitmap(),film.name,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
            else if (error) Text("无法读取这张壁纸",color=palette.onSurfaceVariant)
            else CircularProgressIndicator()
        }
        Text("仅替换本机「我的」页背景，可随时恢复主题插画。",style=typography.bodyMedium,
            color=palette.onSurfaceVariant)
        if (error) Action("重新加载",Icons.Outlined.Refresh,modifier=Modifier.fillMaxWidth()) { attempt++ }
        else Action(if (saving) "正在应用" else "设为放映室背景",Icons.Outlined.Photo,primary=true,
            enabled=preview != null && !saving,modifier=Modifier.fillMaxWidth()) {
            if (saving || preview == null) return@Action
            saving = true
            model.work {
                val before = model.store.string(PHOTO)
                var staged: String? = null
                try {
                    withContext(Dispatchers.IO) { staged = RoomWallpaper.save(context.noBackupFilesDir,preview) }
                    currentCoroutineContext().ensureActive()
                    if (model.wallpaper !== film || before != model.store.string(PHOTO)) return@work
                    model.replaceRoomPhoto(checkNotNull(staged))
                    staged = null
                    dismiss()
                    model.alert("放映室背景已更新")
                } finally {
                    saving = false
                    val abandoned = staged
                    if (abandoned != null) withContext(NonCancellable + Dispatchers.IO) {
                        RoomWallpaper.file(context.noBackupFilesDir,abandoned)?.delete()
                    }
                }
            }
        }
    }
}
