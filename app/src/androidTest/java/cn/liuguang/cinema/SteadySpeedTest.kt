package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import androidx.media3.exoplayer.analytics.AnalyticsListener
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Keep the original short switching assertion in TransportUiDeviceTest, also measure steady clocks. */
class SteadySpeedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val service get() = checkNotNull(PlaybackService.instance.value)
    private fun report(s: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $s\n") })
    private fun measure(kind: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("speed") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val model = ui.activity.model
        ui.waitUntil(16000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val sample = UUID.randomUUID().toString().take(7)
        val test = InstrumentationRegistry.getArguments().getString("sample")?.takeIf { it in listOf("v240.m3u8","v480.m3u8","master.m3u8","song.mp3","silent.mp4") } ?: "cinema.mp4"
        val film = Film("ephemeral:test","clock","时钟测试",lines = listOf(Line("原画",
            listOf(Episode("片段","http://10.0.2.2:41791/normal/$sample/$test")))))
        val before = model.store.flag("private")
        ui.runOnIdle {
            model.store.put("engine",kind)
            model.store.put("decoder","soft")
            model.store.put("speed",1f)
            model.store.put("private",true)
            model.play(Playback(film))
        }
        try {
            ui.waitUntil(18000) { ui.runOnUiThread { PlaybackService.instance.value?.player?.run { isPlaying && currentPosition > 1200 } == true } }
            val dropouts = java.util.concurrent.atomic.AtomicInteger()
            ui.runOnIdle {
                service.exo?.addAnalyticsListener(object: AnalyticsListener {
                    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime,bufferSize: Int,bufferSizeMs: Long,elapsedSinceLastFeedMs: Long) {
                        dropouts.incrementAndGet()
                    }
                })
            }
            fun mark() = ui.runOnUiThread { SystemClock.elapsedRealtime() to service.player.currentPosition }
            ui.runOnIdle {
                assertEquals(kind=="exo",service.exo != null)
                service.player.setPlaybackSpeed(3f)
            }
            val change = mark()
            SystemClock.sleep(1400)
            val stable = mark()
            fun rate(start: Pair<Long,Long>,end: Pair<Long,Long>) =
                ((end.second-start.second).toDouble()/(end.first-start.first))
            val observed = ArrayList<Double>()
            var last = stable
            repeat(6) {
                SystemClock.sleep(1000)
                val end = mark()
                observed += rate(last,end)
                last = end
                ui.runOnIdle {
                    assertEquals(3f,service.player.playbackParameters.speed,.01f)
                    assertTrue(service.player.isPlaying)
                    assertEquals(kind=="exo",service.exo != null)
                }
            }
            val ratio = rate(stable,last)
            ui.runOnIdle {
                val engine = service.exo
                if (engine != null) {
                    val video = engine.videoDecoderCounters
                    val audio = engine.audioDecoderCounters
                    report("$test decoder=${service.decoderName} size=${engine.videoSize.width}x${engine.videoSize.height} " +
                        "buffers=${engine.totalBufferedDuration} frames=${video?.renderedOutputBufferCount} " +
                        "lost=${video?.droppedBufferCount} skipped=${video?.skippedOutputBufferCount} " +
                        "audio=${audio?.renderedOutputBufferCount} underruns=${dropouts.get()}")
                }
            }
            report("$kind api=${Build.VERSION.SDK_INT} first=${rate(change,stable)} steady=$ratio samples=$observed")
            assertTrue(rate(change,stable) > 1.0)
            assertTrue("3x clock $ratio",ratio in 2.85..3.15)
            assertTrue("unexpected stop/backward jump", observed.all { it > 0 })
            ui.runOnIdle { service.player.setPlaybackSpeed(1f) }
            SystemClock.sleep(900)
            val normal = mark()
            SystemClock.sleep(2400)
            val original = rate(normal,mark())
            report("$kind return=$original")
            assertTrue("1x clock $original",original in .85..1.15)
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end(); model.store.put("private",before) }
        }
    }
    @Test fun exo() = measure("exo")
    @Test fun ijk() = measure("ijk")
}
