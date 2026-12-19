@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.player.BufferPlan
import cn.liuguang.cinema.player.ManifestProbe
import cn.liuguang.cinema.player.WarmCache
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Real player and cache over loopback. Same MP3 and path suffix for VOD
 * and an unknown-length radio response with a gap after the first 2.56 s. */
class RadioDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private fun log(value: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $value\n") })

    private fun playback(mode: String): Playback {
        val physical = InstrumentationRegistry.getArguments().getString("physicalQa") == "1"
        val host = if (physical) "127.0.0.1" else "10.0.2.2"
        val url = "http://$host:41791/$mode/${UUID.randomUUID().toString().take(8)}/song.mp3"
        return Playback(singleFilm("回环测试",url,"fixture"),audio=true)
    }

    @Test fun radioStartupReservesAudioAcrossGapWithoutCachingLiveBytes() {
        verify("radio")
    }

    @Test fun finiteSongRemainsCacheable() {
        verify("normal")
    }

    private fun verify(mode: String) = runBlocking {
        val item = playback(mode)
        val probe = checkNotNull(ManifestProbe.forItem(item))
        check(WarmCache.eligible(item))
        val before = withContext(Dispatchers.IO) { WarmCache.bytes(context) }
        val source = WarmCache.source(context,item,"",probe)
        var stalls = 0
        var first = -1L
        var initial = -1L
        var advance = 0L
        var output = 0
        withContext(Dispatchers.Main) {
            val player = ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(source))
                .setLoadControl(BufferPlan.plan(1,false,false,false,256).loadControl()).build()
            try {
                player.volume = 0f
                val started = SystemClock.elapsedRealtime()
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_BUFFERING && first >= 0L) stalls++
                    }
                    override fun onIsPlayingChanged(value: Boolean) {
                        if (value && first < 0) {
                            first = SystemClock.elapsedRealtime()-started
                            initial = player.totalBufferedDuration
                        }
                    }
                })
                player.setMediaItem(androidx.media3.common.MediaItem.fromUri(item.episode.url))
                player.prepare()
                player.play()
                withTimeout(20_000) {
                    while (player.currentPosition < if (mode == "radio") 9100L else 1200L) {
                        check(player.playerError == null) { player.playerError?.errorCodeName.orEmpty() }
                        delay(60)
                    }
                }
                output = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                advance = player.currentPosition
            } finally { player.release() }
        }
        val delta = withContext(Dispatchers.IO) { WarmCache.bytes(context) } - before
        log("mode=$mode start=$first initial=$initial advance=$advance audio=$output stalls=$stalls cacheDelta=$delta")
        assertTrue(first >= 0 && output > 12)
        assertEquals("rebuffer events",0,stalls)
        if (mode == "radio") assertEquals("live bytes entered VOD cache",0L,delta)
        else assertTrue("finite MP3 did not reach VOD cache",delta>0)
    }
}
