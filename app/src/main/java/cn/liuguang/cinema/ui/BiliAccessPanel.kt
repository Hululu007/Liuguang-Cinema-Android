@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService

@Composable internal fun BiliAuthorization(model: CinemaModel, prompt: BiliLoginPrompt, activity: MainActivity) {
    fun close() = model.closeBiliLogin(prompt)
    DisposableEffect(activity) {
        activity.refreshPip()
        onDispose { activity.refreshPip() }
    }
    if (!prompt.scanning) {
        val expired = prompt.problem?.expired == true && model.store.string("bili.session").isNotBlank()
        Confirm(if (expired) "重新登录哔哩哔哩" else "登录哔哩哔哩",
            (if (expired) "本机登录已过期。" else "游客暂时无法播放正片。") +
                "登录后会重试当前集。会员、单独购买和地区限制以哔哩哔哩返回的权限为准。",
            "去登录",::close) { prompt.scanning = true }
        return
    }
    if (prompt.verified) {
        LifecycleResumeEffect(prompt) {
            close()
            onPauseOrDispose {}
        }
        return
    }
    Dialog(onDismissRequest=::close,
        properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        Box(Modifier.fillMaxSize().background(palette.surface.copy(alpha=1f))) {
            AuthorizationPage(model,LoginSite.BILI,::close) { result ->
                if (result is LoginStep.Bili && model.biliPrompt === prompt) prompt.verified = true
            }
        }
    }
}

@Composable internal fun BiliDetailAccess(model: CinemaModel, state: DetailState, tv: Boolean = false) {
    val film = state.film
    val site = model.catalog.find(film.site)
    val episode = film.lines.getOrNull(state.line)?.episodes?.getOrNull(state.index)
    val official = remember(site,film.site,episode) {
        film.site == "bili" || site?.bili == true ||
            episode != null && runCatching { BiliWebPage.parse(episode.url) }.getOrNull()!=null
    }
    if (!official || state.loading) return
    val revision by model.store.siteAccountRevision.collectAsState()
    if (!remember(revision,site,film.site) { model.catalog.biliOrigin(model.store,film) }) return
    val session = remember(revision) { model.store.string("bili.session").isNotBlank() }
    if (session && state.error.isEmpty()) {
        Text("哔哩哔哩已登录 · 按账号权限获取画质和音质",
            Modifier.padding(vertical=6.dp),style=typography.bodySmall,color=if (tv) pearl else palette.onSurfaceVariant)
        return
    }
    fun signIn() {
        model.askBiliLogin(valid={
            model.screen == Screen.Detail && model.detail?.film?.identity == film.identity &&
                model.catalog.find(film.site) === site && model.catalog.biliOrigin(model.store,film)
        }) {
            if (state.error.isNotBlank() || film.lines.isEmpty()) model.open(film)
            else model.alert("已登录哔哩哔哩，播放时将使用当前账号")
        }
    }
    val label = if (session) "重新登录哔哩哔哩" else "登录哔哩哔哩"
    if (tv) TvCommand(label,Icons.Outlined.AccountCircle) { signIn() }
    else Entry(label,"查看本集可用的更高画质和音质", Icons.Outlined.AccountCircle,::signIn)
}

@Composable internal fun BiliTrackAccess(model: CinemaModel, engine: PlaybackService, media: Playback) {
    val access = media.biliAccess ?: return
    val revision by model.store.siteAccountRevision.collectAsState()
    val local = remember(revision,access) { access.allowed && model.catalog.biliOrigin(model.store,media.film) }
    if (!local) {
        Text("哔哩哔哩 · 游客播放",Modifier.padding(14.dp),style=typography.bodyMedium,color=palette.onSurfaceVariant)
        return
    }
    val busy = model.biliRefresh === media
    val session = remember(revision) { model.store.string("bili.session").isNotBlank() }
    val title = when {
        busy -> "正在更新画质和音质…"
        !session -> "登录哔哩哔哩"
        !access.signedIn -> "使用已登录的哔哩哔哩账号"
        else -> "哔哩哔哩已登录 · 刷新档位"
    }
    val subtitle = when {
        busy -> "正在核对本集的可用档位"
        access.hint.isNotBlank() -> access.hint
        !session -> "登录后查看本集可用的更高画质和音质"
        else -> "按账号权限获取本集画质和音质，保留播放进度"
    }
    Entry(title,subtitle,if (session) Icons.Outlined.Refresh else Icons.Outlined.AccountCircle) {
        if (!busy) model.refreshBiliTracks(engine,media)
    }
}
