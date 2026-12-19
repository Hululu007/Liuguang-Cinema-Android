@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import androidx.compose.runtime.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*

/** Keep the continuation on the requesting page. Sign-in may complete while
 * the provider app is in front. Never start or resume playback behind it. */
internal class BiliLoginPrompt(
    val problem: BiliPermissionProblem?,
    val valid: () -> Boolean,
    val complete: () -> Unit,
    val paused: Playback?
) {
    var scanning by mutableStateOf(problem == null)
    var verified by mutableStateOf(false)
}

internal fun CinemaModel.askBiliLogin(problem: BiliPermissionProblem? = null,
                                      valid: () -> Boolean, complete: () -> Unit) {
    if (biliPrompt != null || store.flag("private") || !valid()) return
    val engine = PlaybackService.instance.value
    val paused = if (screen == Screen.Player && engine != null && !engine.ended && engine.player.playWhenReady)
        engine.current?.also { engine.player.pause() } else null
    biliPrompt = BiliLoginPrompt(problem,valid,complete,paused)
}

internal fun CinemaModel.closeBiliLogin(prompt: BiliLoginPrompt) {
    if (biliPrompt !== prompt) return
    biliPrompt = null
    val valid = !store.flag("private") && prompt.valid()
    val engine = PlaybackService.instance.value
    if (valid && prompt.paused != null && engine?.current === prompt.paused &&
        !engine.ended && prompt.paused.biliAccess?.usable(store)!=false) engine.player.play()
    if (!prompt.verified) return
    if (valid) prompt.complete() else alert("已登录哔哩哔哩，原播放内容已变化")
}

internal fun CinemaModel.refreshBiliTracks(engine: PlaybackService, item: Playback) {
    fun current() = engine.current === item && screen == Screen.Player && !preparingPlayback &&
        item.biliAccess?.allowed == true && catalog.biliOrigin(store,item.film)
    if (!current() || biliRefresh === item) return
    if (store.string("bili.session").isBlank()) {
        askBiliLogin(valid=::current) { refreshBiliTracks(engine,item) }
        return
    }
    biliRefresh = item
    work {
        try {
            val fresh = withTimeoutOrNull(18_000) { catalog.refreshBili(store,item) }
                ?: throw UserProblem("查询超时，已保留当前播放")
            currentCoroutineContext().ensureActive()
            if (current() && engine.replaceBili(item,fresh)) playback = engine.current
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: BiliPermissionProblem) {
            if (current()) {
                if (e.expired) askBiliLogin(e,::current) { refreshBiliTracks(engine,item) }
                else alert(e.forUser())
            }
        } catch (e: Exception) {
            if (current()) alert(e.forUser())
        } finally {
            if (biliRefresh === item) biliRefresh = null
        }
    }
}
