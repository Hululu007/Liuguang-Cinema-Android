@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.ContentDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import cn.liuguang.cinema.platform.Reading
import cn.liuguang.cinema.player.Offline
import kotlinx.coroutines.CancellationException

internal fun offlineDocument(uri: Uri?) = uri?.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }

internal fun offlineFilePicker(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
    .putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("video/*","audio/*"))
    .putExtra(Intent.EXTRA_LOCAL_ONLY,true)
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

/** Keep the online player, account vault lookups, sidecar discovery and plugins out
 * of local-file playback. A content grant is used for this selection only. */
@Composable internal fun OfflineHome(incoming: Uri?, canRead: Boolean, close: () -> Unit, read: (Reading) -> Unit) {
    val context = LocalContext.current
    var source by remember { mutableStateOf<LocalSource?>(null) }
    var pending by remember(incoming) { mutableStateOf<Uri?>(null) }
    var failure by remember { mutableStateOf("") }
    var downloads by remember { mutableStateOf<List<Offline.LocalDownload>?>(null) }
    var browse by remember { mutableStateOf(false) }
    fun select(uri: Uri?) {
        // EXTRA_LOCAL_ONLY is a request. Do not probe a provider, even for the
        // file name or MIME type, before the user confirms this selection.
        pending = offlineDocument(uri)
        failure = if (pending == null) "请选择设备上的音频或视频文件。" else ""
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) select(it.data?.data)
    }
    fun chooseFile() {
        try { picker.launch(offlineFilePicker()) }
        catch (_: Exception) { failure = "此设备没有可用的本地文件选择器，请从系统文件管理器打开音视频。" }
    }

    val playback = source
    if (playback != null) {
        OfflinePlayer(playback) { error -> failure = error; source = null }
        return
    }
    BackHandler { if (browse) browse = false else close() }
    pending?.let { selected ->
        val cancel = remember { FocusRequester() }
        val television = systemTelevision()
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("确认文件来源") },
            text = { Text("请确认文件已保存在设备上。若文件只在云端，提供文件的应用可能自行联网下载并消耗流量。流光影院会保持离线。") },
            dismissButton = {
                TextButton({ pending = null },Modifier.focusRequester(cancel)) { Text("取消") }
                if (television) LaunchedEffect(selected) { cancel.requestFocus() }
            },
            confirmButton = {
                TextButton({
                    if (pending == selected) {
                        pending = null
                        source = LocalSource.File(selected)
                    }
                }) { Text("继续打开") }
            }
        )
    }
    LaunchedEffect(browse) {
        if (browse && downloads == null) {
            try { downloads = Offline.completed(context) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure = "无法读取离线媒体索引，原文件已保留。"; browse = false }
        }
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp),contentAlignment=Alignment.Center) {
        FeedList(Modifier.widthIn(max=540.dp).fillMaxWidth(),viewport=Modifier.testTag("offline-home"),
            state=key(browse) { rememberLazyListState() },
            enabled=pending == null,television=systemTelevision(),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            item {
                Text("流光影院",style=typography.labelLarge,color=palette.primary)
                Text(if (browse) "已下载媒体" else "离线模式",style=typography.headlineMedium)
            }
            if (failure.isNotBlank()) item { Text(failure,color=palette.error) }
            if (browse) {
                item { OutlinedButton({ browse = false; failure = "" }) { Text("返回离线首页") } }
                val files = downloads
                when {
                    files == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    files.isEmpty() -> item { Text("这台设备上暂无已完成的下载。") }
                    else -> items(files,key={ it.id }) { row ->
                        OutlinedButton({ source = LocalSource.Download(row); failure = "" },Modifier.fillMaxWidth()) {
                            Text(row.title,maxLines=2,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            } else {
                item {
                    Text(if (canRead) "可播放本地音视频和已完成的下载。请优先选择设备上的文件，云盘等应用可能自行联网。原有资料会保留。"
                        else "暂时无法读取协议，请核对安装包。你仍可以离线播放。",color=palette.onSurfaceVariant)
                }
                if (incoming != null) item {
                    Button({ select(incoming) },Modifier.fillMaxWidth()) { Text("播放传入的文件") }
                }
                item { Button(::chooseFile,Modifier.fillMaxWidth()) { Text("打开本地文件") } }
                item { OutlinedButton({ browse = true; failure = "" },Modifier.fillMaxWidth()) { Text("查看已下载媒体") } }
                if (canRead) {
                    item { HorizontalDivider() }
                    item {
                        Text("协议与功能",style=typography.titleMedium)
                        Text("重新阅读并同意用户协议后，可使用完整功能。",style=typography.bodyMedium)
                    }
                    item { OutlinedButton({ read(Reading.Agreement) },Modifier.fillMaxWidth()) { Text("重新阅读用户协议") } }
                    item { TextButton({ read(Reading.Notice) }) { Text("查看免责声明") } }
                }
            }
        }
    }
}

private sealed interface LocalSource {
    data class File(val uri: Uri) : LocalSource
    data class Download(val row: Offline.LocalDownload) : LocalSource
}

@Composable private fun OfflinePlayer(source: LocalSource, exit: (String) -> Unit) {
    val app = LocalContext.current.applicationContext
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val player = remember { ExoPlayer.Builder(app).build() }
    val latestExit by rememberUpdatedState(exit)
    BackHandler { exit("") }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                latestExit(if (generateSequence<Throwable>(error) { it.cause }.take(12).any { it is Offline.DynamicManifest })
                    "此下载使用动态清单，请选择已完整下载的点播媒体。"
                    else "离线播放失败，请检查文件权限、格式或下载是否完整。")
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(source) {
        try {
            val media = when (source) {
                // Progressive only. A playlist chosen as a file cannot request a
                // remote manifest, key, subtitle or child stream.
                is LocalSource.File -> ProgressiveMediaSource.Factory { ContentDataSource(app) }
                    .createMediaSource(MediaItem.fromUri(source.uri))
                is LocalSource.Download -> Offline.localMedia(app,source.row)
            }
            player.setMediaSource(media)
            player.prepare()
            player.playWhenReady = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { latestExit("无法读取此媒体，请检查文件和离线缓存。") }
    }
    LaunchedEffect(lifecycle) { if (!lifecycle.isAtLeast(Lifecycle.State.STARTED)) player.pause() }
    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        AndroidView({ context -> PlayerView(context).apply { this.player = player; keepScreenOn = true } },
            Modifier.fillMaxSize(),onRelease={ it.player = null })
        FilledTonalButton({ exit("") },Modifier.align(Alignment.TopStart).padding(12.dp)) { Text("返回") }
    }
}
