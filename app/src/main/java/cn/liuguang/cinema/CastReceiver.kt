@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import java.io.IOException
import kotlinx.coroutines.*
import org.json.JSONObject

/** The model owns a single confirmed cast across window resizes, rotation and PiP. */
internal class CastReceiver(private val model: CinemaModel) {
    private var job: Job? = null
    var connecting by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set

    fun clearMessage() { if (job?.isActive != true) status = "" }
    fun cancel() {
        job?.cancel()
    }

    fun join(code: String) {
        if (job?.isCompleted == false || model.screen != Screen.Cast) return
        if (Casting.address(code) != false) { status = "请扫描电脑播放器的投屏码"; return }
        job = model.viewModelScope.launch {
            connecting = true
            status = "正在连接电脑…"
            val state = Session(ComputerCast(code))
            try {
                state.serve()
            } catch (ex: CancellationException) {
                status = ""
                throw ex
            } catch (ex: Exception) {
                status = if (ex is UserProblem) ex.forUser() else "投屏已断开，请在电脑重新打开投屏码"
                model.alert(status)
            } finally {
                connecting = false
                state.finish()
            }
        }
    }

    private inner class Session(val channel: ComputerCast) {
        var command: CastCommand? = null
        var applied: CastCommand? = null
        var identity = ""
        var previousIdentity = ""
        var started = false
        var launched = 0L
        var attached = false
        var disconnected = 0L
        fun owns() = identity.isNotEmpty() && model.playback?.film?.identity == identity && model.playback?.cast != null
        fun service() = PlaybackService.instance.value?.takeIf {
            it.current?.film?.identity == identity && it.current?.cast != null
        }

        suspend fun serve() {
            while (currentCoroutineContext().isActive) {
                val socket = channel.connect()
                var failed = false
                try {
                    exchange(socket)
                    return
                } catch (error: IOException) {
                    failed = true
                    socket.ws.cancel()
                    if (identity.isNotEmpty() && !owns()) return
                    val now = SystemClock.elapsedRealtime()
                    if (!owns()) throw UserProblem("无法连接电脑，请确认同一局域网并保持投屏页开启")
                    if (disconnected == 0L) disconnected = now
                    if (now-disconnected >= 13000) throw error
                    status = "正在重新连接电脑…"
                    delay(950)
                    if (!owns()) return
                } finally {
                    if (!failed) {
                        if (identity.isEmpty()) socket.ws.cancel() else socket.exit()
                    }
                }
            }
        }

        suspend fun exchange(socket: ComputerCast.Socket) {
            var received = false
            while (currentCoroutineContext().isActive) {
                if (identity.isEmpty() && model.screen != Screen.Cast || identity.isNotEmpty() && !owns()) return
                val event = withTimeoutOrNull(if (received) 650L else 6500L) { socket.events.receiveCatching() }
                if (event == null && !received) throw IOException("连接超时")
                if (event != null) {
                    event.exceptionOrNull()?.let { throw it }
                    val message = event.getOrNull() ?: return
                    val json = JSONObject(message)
                    if (identity.isNotEmpty() && !owns() || identity.isEmpty() && model.screen != Screen.Cast) return
                    if (json.optString("type") == "end") { status = "电脑已收回播放"; return }
                    val next = CastCommand(json)
                    val last = command
                    received = true
                    disconnected = 0L
                    if (next.after(last)) {
                        if (last == null || next.version != last.version) {
                            if (last == null && model.screen != Screen.Cast || last != null && !owns()) return
                            val item = channel.playback(next)
                            previousIdentity = identity
                            identity = item.film.identity
                            launched = SystemClock.elapsedRealtime()
                            started = false
                            attached = false
                            connecting = false
                            model.presentCast(item, continuation = last != null)
                            applied = next
                        }
                        command = next
                        connecting = false
                    }
                    status = "已连接电脑"
                }
                if (!owns()) return
                val cmd = command ?: continue
                val engine = service()
                if (engine == null) {
                    if (attached) return
                    if (SystemClock.elapsedRealtime()-launched > 10000) throw UserProblem("播放器启动超时")
                    socket.send(JSONObject().put("type","idle"))
                    continue
                }
                attached = true
                if (engine.failure.isNotEmpty()) throw UserProblem("无法接收当前格式，可在电脑更换片源")
                val player = engine.player
                val previous = applied
                if (previous != null) {
                    if (cmd.level != previous.level) player.volume = cmd.volume / 100f
                    if (cmd.seek != previous.seek) player.seekTo(cmd.position)
                    if (cmd.pause != previous.pause) player.playWhenReady = !cmd.paused
                }
                applied = cmd
                val state = when {
                    player.playbackState == Player.STATE_ENDED -> "ended"
                    player.playbackState != Player.STATE_READY -> "waiting"
                    !player.playWhenReady -> "paused"
                    player.isPlaying -> "playing"
                    else -> "waiting"
                }
                if (!started && state == "playing") {
                    started = true
                    socket.send(cmd.feedback("start"))
                }
                socket.send(cmd.feedback("state").put("state",state).put("duration",player.duration.coerceAtLeast(0L))
                    .put("seekable",player.isCurrentMediaItemSeekable).put("position",player.currentPosition.coerceAtLeast(0L))
                    .put("rate",player.playbackParameters.speed.toDouble()))
            }
        }

        fun finish() {
            if (status == "已连接电脑" || status == "正在重新连接电脑…" || status == "正在连接电脑…") status = "投屏已结束"
            if (!owns()) return
            // A replacement command can arrive before the composable attaches the new item.
            PlaybackService.instance.value?.let { engine ->
                val item = engine.current
                if (item?.cast != null && (item.film.identity == identity || item.film.identity == previousIdentity))
                    engine.end()
            }
            model.playback = null
            model.playingVisible = false
            if (model.screen == Screen.Player) model.back()
            else model.stack.removeAll { it == Screen.Player }
        }
    }
}
