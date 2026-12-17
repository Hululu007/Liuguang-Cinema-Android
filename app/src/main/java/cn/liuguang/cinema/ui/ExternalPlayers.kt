package cn.liuguang.cinema.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.player.ExternalPlayback
import kotlinx.coroutines.CancellationException

@Composable internal fun ExternalPlayers(state: Overlay, item: Playback) {
    val source = remember { item }
    val activity = state.activity
    val local = source.episode.url.startsWith("content://")
    val focus = remember { FocusRequester() }
    val tv = LocalLayout.current.tv
    var targets by remember { mutableStateOf<List<ExternalPlayback.Target>?>(null) }
    var failure by remember { mutableStateOf("") }
    LaunchedEffect(item) {
        if (state.drawer != Drawer.External) return@LaunchedEffect
        if (item !== source || !ExternalPlayback.allowed(source)) {
            state.backInDrawer()
            return@LaunchedEffect
        }
        targets = try { ExternalPlayback.targets(activity.applicationContext,source) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = "无法读取播放器列表，请稍后重试"; emptyList() }
    }
    LaunchedEffect(targets) {
        if (tv && targets != null && state.drawer == Drawer.External) focus.requestFocus()
    }

    fun open(target: ExternalPlayback.Target) {
        if (state.drawer != Drawer.External || state.engine.current !== source || target !in targets.orEmpty()) return
        val player = state.player
        val playing = player.playWhenReady
        val intent: Intent = ExternalPlayback.intent(source,player.currentPosition)
            .setComponent(target.component)
        player.pause()
        state.engine.persist()
        activity.refreshPip()
        try {
            activity.startActivity(intent)
            state.dismissDrawer()
        } catch (e: RuntimeException) {
            failure = when (e) {
                is ActivityNotFoundException -> "这个应用已不可用，请选择其他播放器"
                is SecurityException -> "没有转交此文件的权限，请从文件选择器重新打开"
                else -> "此播放器未能打开媒体，请选择其他播放器"
            }
            if (playing && state.engine.current === source && state.player === player) player.play()
        }
    }
    Column(Modifier.fillMaxWidth().focusRequester(focus),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(if (local) "仅授予所选播放器临时读取本文件的权限。"
            else "将分享本集的播放地址，不附加登录请求头。请只选择可信应用。",
            style=typography.bodyMedium,color=palette.onSurfaceVariant)
        Text("本机暂停并保留进度。能否从当前位置接播取决于所选播放器。",
            style=typography.bodySmall,color=palette.onSurfaceVariant)
        if (failure.isNotEmpty()) Text(failure,color=palette.error)
        val apps = targets
        when {
            apps == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            apps.isEmpty() && failure.isEmpty() -> Hint("未找到可打开此媒体的播放器，请先安装支持该格式的应用。")
            else -> apps.forEach { target ->
                Entry(target.title,target.component.packageName,Icons.AutoMirrored.Outlined.OpenInNew) { open(target) }
            }
        }
        Action("取消") { state.backInDrawer() }
    }
}
