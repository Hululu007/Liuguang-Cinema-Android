@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*

/** Optional real player pass in the empty guest installation. A short catalog
 * decode probe alone cannot prove a running player handed off or respected a lock. */
internal object LiveTierPlayerProbe {
    suspend fun run(request: Playback, duration: Long, manual: Boolean, observe: Boolean = false, log: (String)->Unit) = withContext(Dispatchers.Main) {
        val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<MainActivity>().single()
        check(inventoryGuest(host.packageName))
        val net = host.getSystemService(ConnectivityManager::class.java)
        check(net.getNetworkCapabilities(net.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)==true)
        check(host.model.playback==null && (if (observe) !manual && request.episode.url.web() else request.live && request.liveTiers.size>1))
        val tiers = request.liveTiers
        val first = if (observe) 0 else tiers.indexOfFirst { it.selected(request) }
        if (!observe) check(first>=0 && first<tiers.lastIndex)
        val safe = request.copy(film=request.film.copy(name="直播画质测试",picture="",wide="",actor=""))
        val entry = PlaybackService.instance.value
        check(entry?.current==null)
        val model = host.model
        var detach: (() -> Unit)? = null
        try {
            model.play(safe)
            val service = withTimeout(12_000) {
                while (PlaybackService.instance.value?.current?.film?.identity != request.film.identity) delay(10)
                requireNotNull(PlaybackService.instance.value)
            }
            service.player.volume = 0f
            if (!observe) check(service.sourceAutomatic && service.canAdaptSource)
            var behind = 0
            var errors = 0
            val events = object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) behind++
                    else errors++
                    log("errorCode=${error.errorCode} behind=$behind other=$errors")
                }
            }
            if (observe) {
                val observed = service.player
                observed.addListener(events)
                detach = { observed.removeListener(events) }
            }
            var start = SystemClock.elapsedRealtime()
            val opened = start
            var handoffs = 0
            var previous = first
            var waiting = false
            var pauses = 0
            var sent = false
            var lastImage = opened
            var lastAudio = opened
            var frames = 0
            var audio = 0
            var drops = 0
            while (SystemClock.elapsedRealtime()-start < duration) {
                delay(100)
                val now = SystemClock.elapsedRealtime()
                val current = requireNotNull(service.current)
                check(service.failure.isEmpty() && (observe || current.live && current.liveTiers==tiers))
                check(!observe || current.film.identity==request.film.identity)
                val at = if (observe) 0 else tiers.indexOfFirst { it.selected(current) }
                check(at>=0)
                if (at != previous) {
                    check(at==previous+1 && handoffs<tiers.lastIndex)
                    log("handoff=$previous-$at elapsed=${now-opened}ms frames=$frames audio=$audio stalls=$pauses dropped=$drops auto=${service.sourceAutomatic}")
                    handoffs++
                    previous = at
                    frames = 0
                    audio = 0
                    pauses = 0
                    waiting = false
                    if (handoffs==1) start = now
                }
                val player = requireNotNull(service.exo)
                player.volume = 0f
                val v = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                val a = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                if (v>frames) lastImage=now
                if (a>audio) lastAudio=now
                frames=v
                audio=a
                drops=player.videoDecoderCounters?.droppedBufferCount ?: 0
                if (!waiting && service.buffering && frames>0) pauses++
                waiting=service.buffering
                if (manual && !sent && frames>=20 && audio>=12) {
                    // Cancel a pending switch by reselecting the current tier, then switch once.
                    service.changeLiveTier(current,tiers[first+1])
                    service.changeLiveTier(current,tiers[first])
                    check(!service.sourceAutomatic)
                    delay(650)
                    check(service.current===current)
                    service.automaticStream(current)
                    check(service.sourceAutomatic)
                    service.changeLiveTier(current,tiers[first+1])
                    check(!service.sourceAutomatic)
                    sent = true
                }
            }
            val now = SystemClock.elapsedRealtime()
            log("active=$previous count=$handoffs elapsed=${now-opened}ms frames=$frames audio=$audio dropped=$drops stalls=$pauses auto=${service.sourceAutomatic} videoAge=${now-lastImage} audioAge=${now-lastAudio}")
            check(frames>=30 && audio>=30 && now-lastImage<1500 && now-lastAudio<1500)
            if (manual) check(sent && handoffs==1 && !service.sourceAutomatic)
            if (observe) {
                log("dynamic=${service.player.isCurrentMediaItemLive} behind=$behind other=$errors")
            } else {
                val last = requireNotNull(service.current)
                service.changeLiveTier(last,tiers[(previous+1)%tiers.size])
            }
        } finally {
            detach?.invoke()
            model.playback=null
            model.playingVisible=false
            if (model.screen==Screen.Player) model.back()
            PlaybackService.instance.value?.end()
        }
        delay(1500)
        check(PlaybackService.instance.value?.current == null && model.playback == null)
        log("exit=ok")
    }
}
