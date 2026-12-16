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
import cn.liuguang.cinema.data.LocalFiles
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
        val uri = remember(photo) { photo.toUri().providerItem() }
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
                val old = model.store.string(PHOTO)
                model.store.put(PHOTO,uri.toString())
                if (old.isNotBlank() && old != uri.toString()) withContext(Dispatchers.IO) { LocalFiles.forget(resolver,old) }
            } else model.alert("无法保留这张照片的读取权限，请换一张本机照片")
        }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(),{ select(it) })
    val files = rememberLauncherForActivityResult(ReadDocument(persist = true),{ select(it) })
    LensButton(Icons.Outlined.AddPhotoAlternate,"放映室背景") { showing = true }
    if (showing) Form("放映室背景",{ showing = false }) {
        Text("只在这台设备的「我的」页显示，原图留在相册。",style = typography.bodyMedium,color = palette.onSurfaceVariant)
        Action(if (photo.isEmpty()) "选择照片" else "更换照片",Icons.Outlined.PhotoLibrary,true,modifier = Modifier.fillMaxWidth()) {
            showing = false
            runCatching { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                .onFailure { runCatching { files.launch(arrayOf("image/*")) }.onFailure { model.alert("没有可用的照片选择器") } }
        }
        if (photo.isNotEmpty()) Action("恢复主题插画",Icons.Outlined.Restore,modifier = Modifier.fillMaxWidth()) {
            showing = false
            model.store.put(PHOTO,null)
            model.work { withContext(Dispatchers.IO) { LocalFiles.forget(resolver,photo) } }
        }
        Spacer(Modifier.height(4.dp))
    }
}
