@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.graphics.Bitmap
import android.os.*
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.core.net.toUri
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ColorInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Processes only the synthetic clips from qa/make-picture-media.ps1 in debug app storage. */
class PictureDeviceTest {
    @get:Rule val settings = PlaybackTestSettings()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var activity: MainActivity
    private val service get() = checkNotNull(PlaybackService.instance.value)
    private val player get() = service.player
    private val root get() = activity.window.decorView
    private val directory get() = File(if (args.getString("appPrivate") == "1") runner.targetContext.filesDir
        else runner.targetContext.getExternalFilesDir(null),args.getString("fixtureDir","picture").also {
        require(it.matches(Regex("picture(-[a-f0-9]{32})?")))
    })
    private val display get() = DisplayProfile.read(root.display)
    private val frames get() = service.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0
    private fun report(message:String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })

    private suspend fun wait(stage:String, predicate:()->Boolean) {
        val deadline = SystemClock.elapsedRealtime()+24_000
        while (!predicate()) {
            val active = PlaybackService.instance.value
            if (active?.failure?.isNotBlank() == true || SystemClock.elapsedRealtime() > deadline)
                fail("$stage pos=${active?.player?.currentPosition} route=${active?.pictureRoute} decoder=${active?.decoderName} error=${active?.failure} ${active?.explanation}")
            delay(80)
        }
    }

    private fun runChart(block:suspend () -> Unit) {
        assumeTrue(args.getString("picture")=="1")
        val device = args.getString("physicalQa") == "1"
        val context = runner.targetContext
        check(BuildConfig.DEBUG && if (device) context.packageName == "cn.liuguang.cinema.inventoryqa.debug"
            else context.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        suspend fun exercise() {
            wait("startup") { activity.model.ready }
            val store=activity.model.store
            check(!store.flag("link.enabled") && Account.read(store).isEmpty() && store.string("bili.session").isBlank())
            if (!device) check(activity.model.catalog.entries.value.isEmpty())
            settings.set(store,"private" to true,"engine" to "exo","decoder" to args.getString("decoder","soft"),
                "color" to "auto","render" to "surface","routes" to "manual","speed" to "1.0","mix" to true,
                "tunnel" to false,"backgroundMode" to "pause","clarity" to false,"restoreColor" to false)
            try { block() } finally {
                activity.model.run { playback = null; playingVisible=false; if (screen == Screen.Player) back() }
                PlaybackService.instance.value?.end()
            }
        }
        if (device) {
            check(args.getString("appPrivate")=="1")
            val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
            report("foreground-request")
            context.startActivity(android.content.Intent(context,MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            runBlocking(Dispatchers.Main) {
                wait("guest") {
                    val found = monitor.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull { it.hasWindowFocus() && it.model.ready }
                    if (found != null) activity = found
                    found != null
                }
                report("foreground-ready")
                exercise()
            }
        } else ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity=it }
            runBlocking(Dispatchers.Main) { exercise() }
        }
    }

    private suspend fun start(name:String) {
        val file=File(directory,"$name.mp4")
        check(file.isFile && file.length()>10_000) { "Missing fixture $name bytes=${file.length()}" }
        val play=Playback(singleFilm(name,file.toUri().toString()))
        activity.model.play(play)
        if (args.getString("physicalQa") == "1") {
            wait("service") { PlaybackService.instance.value?.current?.title == name }
            player.volume = 0f
        }
        wait("open $name") { PlaybackService.instance.value?.current?.title==name && player.currentPosition>=950 && frames>=2 }
        delay(320)
        val f=checkNotNull(service.inputFormat)
        report("$name ${f.width}x${f.height} fps=${f.frameRate} rate=${f.bitrate} signal=${PicturePolicy.signal(f)} screen=${display.label} route=${service.pictureRoute} codec=${service.decoderName} output=$frames stalls=${service.stalls}")
    }

    private suspend fun pixels(): IntArray {
        val surface=ChartProbe.output(root) as SurfaceView
        val frame=Bitmap.createBitmap(720,480,Bitmap.Config.ARGB_8888)
        val ready=CompletableDeferred<Int>()
        PixelCopy.request(surface,frame,{ ready.complete(it) },Handler(Looper.getMainLooper()))
        assertEquals(PixelCopy.SUCCESS,withTimeout(3500) { ready.await() })
        val pixels=IntArray(frame.width*frame.height)
        frame.getPixels(pixels,0,frame.width,0,0,frame.width,frame.height)
        frame.recycle()
        return pixels
    }

    /** PixelCopy on the same paused synthetic frame. Compare the slopes of
     * already visible edges and check quiet regions separately. */
    private fun compareEdges(before: IntArray, after: IntArray, samePipeline: Boolean) {
        fun y(v: Int) = (((v ushr 16 and 255) * 54 + (v ushr 8 and 255) * 183 + (v and 255) * 19) shr 8)
        val src = IntArray(before.size) { y(before[it]) }
        val dst = IntArray(after.size) { y(after[it]) }
        // A codec-backed surface and an EGL-backed surface may use different
        // texel origins. Estimate one translation for the whole static chart,
        // independently of edge strength. Never mask a geometry change.
        fun error(x: Int, y: Int): Long {
            var sum = 0L
            for (row in 3 until 477 step 2) for (col in 3 until 717 step 2) {
                val p = row*720+col
                sum += abs(src[p]-dst[p+720*y+x])
            }
            return sum
        }
        val initial = error(0,0)
        var offset = 0
        var best = initial
        var deltaX = 0
        var deltaY = 0
        for (y in -2..2) for (x in -2..2) {
            val score = error(x,y)
            if (score < best) {
                deltaX = x
                deltaY = y
                offset = y*720+x
                best = score
            }
        }
        report("edges samePipeline=$samePipeline translation=$deltaX,$deltaY before=$initial aligned=$best")
        assertTrue("Frame origin moved by more than a pixel",abs(deltaX)<=1 && abs(deltaY)<=1)
        var unaligned = 0L
        var edges = 0
        var input = 0L
        var output = 0L
        var quiet = 0
        var residual = 0L
        var overshoot = 0
        var sourcePower = 0L
        var resultPower = 0L
        var peaks = 0
        var sourcePeaks = 0L
        var resultPeaks = 0L
        var localPeaks = 0L
        for (row in 3 until 477) for (col in 3 until 717) {
            val p = row*720+col
            val x = abs(src[p+1]-src[p-1])
            val y = abs(src[p+720]-src[p-720])
            val step = if (x > y) 1 else 720
            val gradient = maxOf(x,y)
            val q = p+offset
            val dx = abs(dst[q+1]-dst[q-1])
            val dy = abs(dst[q+720]-dst[q-720])
            sourcePower += x*x + y*y
            resultPower += dx*dx + dy*dy
            // Test the actual edge maximum as well as its shoulders. A
            // steeper edge moves gradient energy from the shoulders to the peak.
            if (gradient >= 24 && gradient >= abs(src[p] - src[p-2*step]) &&
                gradient > abs(src[p] - src[p+2*step])) {
                peaks++
                sourcePeaks += gradient
                val centre = abs(dst[q+step]-dst[q-step])
                resultPeaks += centre
                // The source peak is already the maximum of three gradients.
                // Measure the same support in the EGL result, including on
                // emulators with fractional decoder-surface sampling offsets.
                localPeaks += maxOf(centre,abs(dst[q]-dst[q-2*step]),abs(dst[q]-dst[q+2*step]))
            }
            if (gradient in 24..156 && abs(src[p+2*step] - src[p-2*step]) >= gradient + 10) {
                edges++
                input += gradient
                unaligned += abs(dst[p+step]-dst[p-step])
                output += abs(dst[q+step]-dst[q-step])
                if (dst[q] !in minOf(src[p-2*step],src[p+2*step])-6..maxOf(src[p-2*step],src[p+2*step])+6)
                    overshoot++
            } else if (gradient <= 1 && abs(src[p]-src[p+2]) + abs(src[p]-src[p-2]) +
                abs(src[p]-src[p+1440]) + abs(src[p]-src[p-1440]) <= 2) {
                quiet++
                residual += abs(dst[q]-src[p])
            }
        }
        check(edges > 500 && quiet > 10000)
        report("edges samples=$edges raw=${unaligned*1.0/input} ratio=${output*1.0/input} overshoot=$overshoot quiet=$quiet meanDelta=${residual*1.0/quiet}")
        report("edges power=${resultPower*1.0/sourcePower} peaks=$peaks peakRatio=${resultPeaks*1.0/sourcePeaks} local=${localPeaks*1.0/sourcePeaks}")
        assertTrue("Peak contrast dropped",peaks > 500 && localPeaks > sourcePeaks)
        if (samePipeline) {
            assertEquals("Shader displaced image",0,offset)
            assertTrue("Enhancement softened visible edges",output > input)
            assertTrue("Centre of edges lost contrast",resultPeaks > sourcePeaks)
        }
        assertTrue("Edge energy dropped",resultPower > sourcePower)
        assertTrue("Too many halos",overshoot*1000 < edges*3)
        assertTrue("Flat region drift",residual <= quiet * 3L)
    }

    @Test fun sdrEnhancement() = runChart {
        start("detail")
        assertEquals(PictureRoute.DIRECT,service.pictureRoute)
        player.pause()
        delay(350)
        val original=ChartProbe.output(root)
        val before=pixels()
        val mark=player.currentPosition
        service.changeVideoOption(checkNotNull(service.current),"clarity","true")
        wait("paused enhancement") { !player.playWhenReady && player.playbackState==Player.STATE_READY && frames>0 }
        delay(700)
        assertTrue(abs(mark-player.currentPosition)<220L)
        assertSame(original, ChartProbe.output(root))
        val after=pixels()
        compareEdges(before,after,samePipeline=false)
        val changed=before.indices.count { i -> abs((before[i] and 255)-(after[i] and 255))>4 }
        report("clarity ${service.pictureRoute} shader=${service.drewClarity} changedBlue=$changed paused=${!player.playWhenReady} mark=$mark")
        assertEquals(PictureRoute.CLARITY,service.pictureRoute)
        assertTrue(service.drewClarity)
        assertTrue("No detail pixels changed",changed>220)
        // Isolate shader gain from the vendor's direct YUV-to-surface path.
        // Same static chart, shader, precision, render target and decoder.
        val zero = object : PictureEffect("shaders/clarity.frag") {
            override fun configure(shader: androidx.media3.common.util.GlProgram, width: Int, height: Int) {
                shader.setFloatsUniform("uPixel",floatArrayOf(1f/width,1f/height))
                shader.setFloatUniform("uStrength",0f)
            }
        }
        val engine = requireNotNull(service.exo)
        engine.setVideoEffects(listOf(zero))
        engine.seekTo(mark+125)
        wait("same-pipeline reference") { zero.drewFrame && engine.playbackState==Player.STATE_READY }
        delay(350)
        assertSame(engine,service.exo)
        assertSame(original,ChartProbe.output(root))
        compareEdges(pixels(),after,samePipeline=true)
        assertFalse(player.playWhenReady)
        service.changeVideoOption(checkNotNull(service.current),"clarity","false")
        wait("disable enhancement") { !player.playWhenReady && player.playbackState==Player.STATE_READY && frames>0 }
        assertEquals(PictureRoute.DIRECT,service.pictureRoute)
        player.play()
        wait("resume") { player.currentPosition>mark+650 && frames>5 }
    }

    private suspend fun transfer(name: String, signal: Signal) {
        val initiallyOn = args.getString("restoreOnStart")=="1"
        settings.set(activity.model.store,"render" to "texture","clarity" to true,"restoreColor" to initiallyOn)
        val suffix=args.getString("signalCodec","")
        require(suffix in listOf("","AV1","VP9","8"))
        start(name+suffix)
        assertEquals(signal,PicturePolicy.signal(checkNotNull(service.inputFormat)))
        assertTrue(service.videoSurface && ChartProbe.output(root) is SurfaceView)
        if (!initiallyOn) {
            assertEquals(PictureRoute.DIRECT,service.pictureRoute)
            val previous = player
            val original=ChartProbe.output(root)
            report("$name switching at ${previous.currentPosition}")
            service.changeVideoOption(checkNotNull(service.current),"restoreColor","true")
            report("$name rebound=${previous !== player}")
            wait("SDR output") { previous !== player && player.isPlaying && frames > 8 }
            assertSame(original,ChartProbe.output(root))
        }
        delay(600)
        val expected = PicturePolicy.route(checkNotNull(service.inputFormat),display,service.options,Build.VERSION.SDK_INT)
        report("$name restore desired=$expected actual=${service.pictureRoute} path=${service.conversion} frames=$frames reason=${service.explanation}")
        assertEquals(expected,service.pictureRoute)
        val colors = ChartProbe.colors(checkNotNull(ChartProbe.output(root)))
        report("$name colors=$colors")
        assertTrue("No colour chart",colors>=5)
        assertFalse(service.drewClarity)
        assertEquals("texture",service.options.rendering)
    }
    @Test fun hdr10() = runChart { transfer("pq",Signal.PQ) }
    @Test fun hybridLogGamma() = runChart { transfer("hlg",Signal.HLG) }

    @Test fun profileSelection() {
        val sdr = DisplayProfile(false,false,false,false)
        val native = DisplayProfile(true,true,true,true)
        val on = PlaybackOptions(restoreColor=true,clarity=true)
        val video = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setFrameRate(24f)
        for ((w,h) in listOf(1920 to 1080,1080 to 1920,1920 to 800,1280 to 720,2048 to 858,1920 to 1088,1440 to 2560)) {
            val expected = if (maxOf(w,h) <= 1920 && minOf(w,h) <= 1080) PictureRoute.CLARITY else PictureRoute.DIRECT
            assertEquals(expected,PicturePolicy.route(video.setWidth(w).setHeight(h).build(),sdr,on,34))
        }
        val info = ColorInfo.Builder().setColorRange(C.COLOR_RANGE_LIMITED).setColorSpace(C.COLOR_SPACE_BT2020)
            .setColorTransfer(C.COLOR_TRANSFER_ST2084).build()
        val pq = Format.Builder().setWidth(3840).setHeight(2160).setFrameRate(60f)
            .setSampleMimeType(MimeTypes.VIDEO_H265).setColorInfo(info).build()
        val hlg = pq.buildUpon().setColorInfo(info.buildUpon().setColorTransfer(C.COLOR_TRANSFER_HLG).build()).build()
        fun dv(profile:String) = pq.buildUpon().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvhe.$profile.06").build()
        for (api in 26..37) {
            for (format in listOf(pq,hlg,dv("05"),dv("07"),dv("08"))) {
                assertTrue(PicturePolicy.nativeSignal(format))
                assertEquals(PictureRoute.DIRECT,PicturePolicy.route(format,native,on,api))
                assertEquals(PictureRoute.DIRECT,PicturePolicy.route(format,sdr,PlaybackOptions(),api))
                assertEquals(PictureRoute.DIRECT,PicturePolicy.route(format,sdr,on.copy(tunnel=true),api))
                assertEquals(PictureRoute.DIRECT,PicturePolicy.route(format,sdr,on.copy(engine="ijk"),api))
            }
            for (format in listOf(pq,hlg,dv("07"),dv("08"))) {
                assertEquals(PictureRoute.TONE_MAP,PicturePolicy.route(format,sdr,on,api))
            }
            assertEquals(PictureRoute.DIRECT,PicturePolicy.route(dv("05"),sdr,on,api))
            assertEquals(PictureRoute.DIRECT,PicturePolicy.route(dv("08"),sdr.copy(pq=true),on,api))
            assertEquals(PictureRoute.TONE_MAP,PicturePolicy.route(hlg,sdr.copy(pq=true),on,api))
            assertEquals(PictureRoute.DIRECT,PicturePolicy.route(dv("08").buildUpon().setColorInfo(null).build(),sdr,on,api))
        }
    }

    /** Side-by-side measurements of equivalent SDR / HDR encoded swatches. */
    @Test fun referenceSwatches() = runChart {
        assumeTrue(args.getString("calibrate")=="1" && !display.pq && !display.hlg)
        settings.set(activity.model.store,"restoreColor" to true)
        suspend fun chart(name:String): List<List<Int>> {
            start(name)
            assertEquals(if (name=="refSDR") PictureRoute.DIRECT else PictureRoute.TONE_MAP,service.pictureRoute)
            val rgb=pixels()
            val patches=(0 until 16).map { n ->
                val point = (n/8*240+120)*720+n%8*90+45
                listOf(16,8,0).map { shift -> (rgb[point] ushr shift) and 255 }
            }
            report("$name gray=${patches.take(8)} warm=${patches.subList(8,11)} path=${service.conversion}")
            return patches
        }
        val reference=chart("refSDR")
        val suffix=args.getString("chartCodec","")
        require(suffix in listOf("","8","VP9"))
        val charts=listOf("refpq"+suffix,"refhlg"+suffix).associateWith { chart(it) }
        for ((name,sample) in charts) {
            val error=sample.flatten().zip(reference.flatten()).map { (a,b) -> abs(a-b) }
            report("$name meanAbsoluteError=${error.average()} peak=${error.maxOrNull()}")
            assertTrue("Neutral steps merged",sample.take(8).zipWithNext().all { (a,b) -> b[1] > a[1]+3 })
            assertTrue("Gray cast",sample.take(8).all { it.max()-it.min() <= 10 })
            assertTrue("Black or white point",sample[0][1]<24 && sample[7][1]>208)
            assertTrue("Warm tone inversion",sample.subList(8,11).all { it[0]>it[1] && it[1]>it[2] })
            assertTrue("Reference error too large",error.average()<26)
        }
    }

    @Test fun ijkMotion() = runChart {
        val name = if (args.getString("ijkUhd") == "1") "uhd60" else "motion60"
        val file = File(directory,"$name.mp4")
        check(file.isFile && file.length() > 10_000)
        settings.set(activity.model.store,"engine" to "ijk","buffer" to 2)
        activity.model.play(Playback(singleFilm(name,file.toUri().toString())))
        wait("IJK $name") {
            PlaybackService.instance.value?.current?.title == name &&
                (service.ijk?.renderedEvents() ?: 0) > 0 && player.currentPosition > 1750
        }
        val ijk = checkNotNull(service.ijk)
        val first = pixels()
        val from = player.currentPosition
        val rates = ArrayList<Float>()
        repeat(14) {
            delay(475)
            rates.add(ijk.fps())
        }
        val median = rates.sorted()[rates.size / 2]
        val progress = player.currentPosition - from
        val last = pixels()
        val moving = first.indices.count { first[it] != last[it] }
        assertTrue("IJK repeated a frozen frame", moving > 1000)
        report("IJK $name ${ijk.decoder()} rate=${ijk.sourceFps()} median=$median changed=$moving progress=$progress stalls=${service.stalls} samples=${rates.map { it.toInt() }}")
        assertTrue(ijk === service.ijk && progress > 5000 && median > 0)
        if (args.getString("requireSmooth") == "1") {
            assertTrue("IJK did not deliver the 60 fps B frames", median >= 57 && service.stalls == 0)
        }
    }

    @Test fun uhdDirect() = runChart {
        settings.set(activity.model.store,"buffer" to 2,"clarity" to true,"restoreColor" to true)
        start("uhd60")
        val original = player
        service.changeVideoOption(checkNotNull(service.current),"clarity","false")
        service.changeVideoOption(checkNotNull(service.current),"clarity","true")
        assertSame(original,player)
        val begin=SystemClock.elapsedRealtime()
        val frameStart=frames
        val from=player.currentPosition
        val initialDrops=checkNotNull(service.exo?.videoDecoderCounters).droppedBufferCount
        wait("measure UHD") { player.currentPosition>from+6900 || service.ended }
        val elapsed=SystemClock.elapsedRealtime()-begin
        val delivered=frames-frameStart
        val dropped=checkNotNull(service.exo?.videoDecoderCounters).droppedBufferCount-initialDrops
        val fps=1000.0*delivered/elapsed
        val smooth=fps>=57 && dropped>=0 && dropped*100L<=(delivered+dropped)*3L && service.stalls==0
        report("UHD frames=$delivered elapsed=$elapsed deliveredFps=$fps drops=$dropped stalls=${service.stalls} pos=${player.currentPosition} budget=${service.targetBytes} smooth=$smooth")
        if (args.getString("requireSmooth")=="1") assertTrue("4K60 delivery below threshold",smooth)
        assertTrue(service.inputFormat?.width==3840 && service.inputFormat?.height==2160)
        assertEquals(PictureRoute.DIRECT,service.pictureRoute)
        assertFalse(service.drewClarity)
        assertTrue(delivered>0)
        assertEquals(0,service.stalls)
    }
}
