package cn.liuguang.cinema

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.offline.Download
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import kotlin.math.abs

/** Run against generated media on the development machine, never a real account. */
class PlayerDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val store get() = CinemaData.vault
    private val service get() = requireNotNull(PlaybackService.instance.value)
    private val player get() = service.player
    private lateinit var activity: MainActivity

    private fun report(message: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    }
    private fun uri(file: String, mode: String = "normal") =
        "http://10.0.2.2:41791/$mode/${UUID.randomUUID().toString().take(8)}/$file"
    private fun movie(file: String, mode: String = "normal", site: String = "ephemeral:test") =
        Playback(singleFilm(file,uri(file,mode),site),audio = file.endsWith(".mp3"))
    private suspend fun await(label: String, timeout: Long = 18000, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime()+timeout
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > end) {
                val s = PlaybackService.instance.value
                fail("$label: engine=${s?.options?.engine} playing=${s?.playing} ms=${s?.player?.currentPosition} state=${s?.player?.playbackState} error=${s?.failure} ${s?.explanation}")
            }
            delay(100)
        }
    }
    private suspend fun start(item: Playback) {
        activity.model.play(item)
        await("open ${item.title}") { PlaybackService.instance.value?.current?.episode?.url == item.episode.url }
    }
    private suspend fun rendered(label: String, offset: Long = 850L, timeout: Long = 18000) {
        await(label,timeout) {
            val output = service.exo?.videoDecoderCounters?.renderedOutputBufferCount?.toLong() ?: service.ijk?.renderedEvents() ?: 0
            service.playing && output > 0 && player.currentPosition >= offset
        }
        val desc = service.ijk?.let { "${it.decoder()} fps=${it.fps()} framesStarted=${it.renderedEvents()}" } ?:
            "${service.decoderName} rendered=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} dropped=${service.exo?.videoDecoderCounters?.droppedBufferCount} audio=${service.exo?.audioDecoderCounters?.renderedOutputBufferCount}"
        report("$label ${service.options.engine} $desc at=${player.currentPosition} buffer=${player.totalBufferedDuration}")
    }
    private fun runPlayer(block: suspend () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("media") == "1")
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        CinemaData.initialize(context)
        val settings = mapOf("engine" to "exo","decoder" to "hardware","color" to "auto","render" to "surface",
            "backgroundMode" to "pause","speed" to "1.0","private" to "true","preload" to "false",
            "routes" to "manual","weak" to "false","adaptive" to "true","buffer" to "1","next" to "false",
            "intro" to "0","outro" to "0","musicOrder" to "Sequence","faceDown" to "false","mix" to "true","tunnel" to "false","aac" to "true")
        val before = settings.keys.associateWith { store.string(it) }
        settings.forEach { (k,v) -> store.put(k,v) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity = it }
                runBlocking(Dispatchers.Main) {
                    await("ready") { activity.model.ready }
                    try { block() } finally {
                        // Follow the player's close flow. Leaving PlayerScreen
                        // mounted after end() spins the indeterminate reconnect
                        // indicator while ActivityScenario waits for UI idle.
                        activity.model.run {
                            playback = null
                            playingVisible = false
                            if (screen == Screen.Player) back()
                        }
                        PlaybackService.instance.value?.end()
                    }
                }
            }
        } finally {
            before.forEach { (k,v) -> store.put(k,v) }
            runBlocking { store.flush() }
        }
    }

    @Test fun extendedExo() = continuousRun("exo")
    @Test fun extendedIjk() = continuousRun("ijk")

    private fun continuousRun(engine: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("soak") == "1")
        runPlayer {
            store.put("engine",engine)
            store.put("decoder","soft")
            val cues = org.json.JSONArray()
            for (i in 1..5700) cues.put(org.json.JSONObject().put("time",i*.2).put("text","流光放映室 · 第 $i 条测试弹幕"))
            val raw = cues.toString()
            assertEquals(5700,TimedText.comments(raw,"","").size)
            val item = movie("long.m3u8").copy(danmaku = raw)
            start(item)
            rendered("Long $engine begin",1000L,30000L)
            assertEquals(engine,service.options.engine)
            val begin = SystemClock.elapsedRealtime()
            val initial = player.currentPosition
            var next = 60L
            var longest = 0L
            var last = initial
            var lastMove = begin
            var lowest = Long.MAX_VALUE
            var final = 0L
            var drift = 0L
            var lastVideo = -1
            var lastAudio = -1
            while (!service.ended) {
                delay(500)
                val now = SystemClock.elapsedRealtime()
                val position = player.currentPosition
                val elapsed = (now-begin)/1000L
                if (position > last) { longest = maxOf(longest,now-lastMove); lastMove = now }
                last = position
                final = maxOf(final,position)
                drift = maxOf(drift,abs(position-initial-(now-begin)))
                assertEquals(engine,service.options.engine)
                assertTrue("$engine failed: ${service.failure}",service.failure.isEmpty())
                assertTrue("$engine motionless at $position",now-lastMove < 10000L)
                assertTrue("$engine did not finish",elapsed < 1200L)
                if (position in 5000L..1110000L && service.exo != null) lowest = minOf(lowest,player.totalBufferedDuration)
                if (elapsed >= next) {
                    val counters = service.exo?.videoDecoderCounters
                    val audio = service.exo?.audioDecoderCounters?.renderedOutputBufferCount ?: -1
                    val video = counters?.renderedOutputBufferCount ?: -1
                    if (service.exo != null) {
                        assertTrue("No new video frames",video > lastVideo)
                        assertTrue("No new audio buffers",audio > lastAudio)
                    }
                    lastVideo = video
                    lastAudio = audio
                    report("Long $engine sec=$elapsed pos=$position video=$video audio=$audio dropped=${counters?.droppedBufferCount} fps=${service.ijk?.fps()} stalls=${service.stalls} drift=$drift gap=$longest")
                    next += 60
                }
            }
            report("Long $engine final=$final elapsed=${SystemClock.elapsedRealtime()-begin} stalls=${service.stalls} maxOffset=$drift maxSampleGap=$longest minBuffer=${lowest.takeIf { it != Long.MAX_VALUE }}")
            assertTrue("End too early at $final",final > 1145000L)
            assertTrue("Presentation clock fell behind by $drift ms",drift < 5000L)
            assertEquals(0,service.stalls)
        }
    }

    @Test fun tripleSpeedAdvancesBothClocks() = runPlayer {
        start(movie("cinema.mp4"))
        for (engine in listOf("exo","ijk")) {
            if (engine != service.options.engine) service.changeEngine(engine)
            rendered("3x ready",player.currentPosition+1100)
            await("3x buffer") { player.totalBufferedDuration > 9000 || service.ijk != null }
            player.setPlaybackSpeed(3f)
            await("3x parameter") { abs(player.playbackParameters.speed-3f) < .01f }
            delay(1000)
            val start = SystemClock.elapsedRealtime()
            val media = player.currentPosition
            val frames = service.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0
            val dropped = service.exo?.videoDecoderCounters?.droppedBufferCount ?: 0
            delay(2600)
            val elapsed = SystemClock.elapsedRealtime()-start
            val progress = player.currentPosition-media
            val decoded = service.exo?.videoDecoderCounters?.let { it.renderedOutputBufferCount-frames }
            val missed = service.exo?.videoDecoderCounters?.let { it.droppedBufferCount-dropped }
            report("3x $engine elapsed=$elapsed progress=$progress fps=${service.ijk?.fps()} presented=$decoded missed=$missed")
            assertTrue("No video at 3x",if (decoded == null) (service.ijk?.fps() ?: 0f)>0f else decoded > 0)
            assertTrue("$engine clock did not play at 3x",progress.toDouble()/elapsed in 2.45..3.55)
            player.setPlaybackSpeed(1f)
        }
    }

    @Test fun switchDecodeAndSeek() = runPlayer {
        start(movie("cinema.mp4"))
        rendered("EXO Surface")
        assertNotNull(service.exo)
        val color = service.exo?.videoFormat?.colorInfo
        assertEquals(C.COLOR_SPACE_BT709,color?.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED,color?.colorRange)
        player.seekTo(21400)
        rendered("Seek",22200)
        player.pause()
        delay(220)
        val mark = player.currentPosition
        store.put("decoder","soft")
        service.changeEngine("ijk")
        await("IJK pause") { service.ijk != null && player.playbackState == Player.STATE_READY && !player.playWhenReady }
        assertTrue(abs(mark-player.currentPosition)<1400)
        player.play()
        rendered("IJK FFmpeg",mark+1200)
        assertTrue(service.ijk!!.decoder().contains("FFmpeg"))
        player.setPlaybackSpeed(1.5f)
        player.seekTo(43100)
        rendered("IJK seek",44400)
        val switched = player.currentPosition
        store.put("render","texture")
        service.changeEngine("exo")
        rendered("EXO software Texture",switched+1400)
        assertEquals(1.5f,player.playbackParameters.speed,.01f)
        assertNotNull(service.exo)
        assertFalse(service.options.surface)
        store.put("decoder","hardware")
        service.changeEngine("ijk")
        rendered("IJK preferred MediaCodec Texture",switched+2800)
        assertEquals(1.5f,player.playbackParameters.speed,.01f)
        assertNotNull(service.ijk)
        player.pause()
        delay(250)
        val paused = player.currentPosition
        delay(600)
        assertTrue(abs(paused-player.currentPosition)<250)
    }

    @Test fun virtualFaceDownPausesOnce() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("gravity") == "1")
        runPlayer {
            store.put("faceDown",true)
            store.put("decoder","soft")
            start(movie("cinema.mp4"))
            rendered("Ready for gravity",1400)
            delay(600)
            report("Face up and playing")
            await("face down pause",18000) { !player.playWhenReady }
            val at = player.currentPosition
            report("Face down paused at $at")
            delay(3500)
            assertFalse(player.playWhenReady)
            assertTrue(abs(player.currentPosition-at) < 250)
            report("Stayed paused after returning face up")
        }
    }

    @Test fun musicQueueAndSystemCommands() = runPlayer {
        val folder = java.io.File(context.cacheDir,"music-${UUID.randomUUID()}").apply { mkdirs() }
        val tracks = withContext(Dispatchers.IO) {
            val data = java.net.URI(uri("song.mp3")).toURL().readBytes()
            listOf("星轨","青色岛屿","暮光与海").map { name ->
                val file = java.io.File(folder,"$name.mp3").apply { writeBytes(data) }
                Film("local",android.net.Uri.fromFile(file).toString(),name,remark = "音乐")
            }
        }
        val queue = requireNotNull(MusicQueue.create(tracks,tracks[0]))
        val session = androidx.media3.session.SessionToken(context,android.content.ComponentName(context,PlaybackService::class.java))
        val future = androidx.media3.session.MediaController.Builder(context,session).buildAsync()
        try {
            start(requireNotNull(queue.track(0)))
            await("controller start") { future.isDone && player.isPlaying && player.currentPosition > 500 }
            val control = future.get()
            await("next enabled") { control.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) }
            assertFalse(control.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS))
            assertFalse(control.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM))
            service.viewing.stopIn(10)
            player.setPlaybackSpeed(1.25f)
            control.seekToNext()
            await("system next") { service.current?.film?.name == tracks[1].name && service.playing && player.currentPosition > 500 }
            assertEquals(1.25f,player.playbackParameters.speed,.01f)
            assertTrue(service.viewing.minutesLeft > 0)
            assertEquals(tracks[1].identity,activity.model.playback?.film?.identity)
            report("System next, timer and speed preserved")
            service.changeEngine("ijk")
            await("transport reattached") { service.ijk != null && service.playing && player.currentPosition > 600 &&
                control.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) }
            control.seekToPrevious()
            await("system previous") { service.current?.film?.name == tracks[0].name && service.playing && player.currentPosition > 400 }
            service.order(QueueOrder.All)
            await("previous enabled") { control.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) }
            control.seekToPrevious()
            await("wrap to last") { service.current?.film?.name == tracks.last().name && service.playing && player.currentPosition > 600 }
            service.order(QueueOrder.One)
            await("known duration") { player.duration > 3000 }
            player.seekTo(player.duration - 1400)
            await("reach end") { player.currentPosition > player.duration - 2400 }
            await("single track repeated") { player.currentPosition in 150..2300 && service.playing }
            assertEquals(tracks.last().id,service.current!!.film.id)
            report("IJK system previous, list wrap and repeat verified")
        } finally {
            androidx.media3.session.MediaController.releaseFuture(future)
            service.end()
            folder.listFiles()?.filter { it.extension == "mp3" }?.forEach { it.delete() }
            folder.delete()
        }
    }

    @Test fun manifestsAndAudio() = runPlayer {
        start(movie("master.m3u8"))
        rendered("EXO HLS")
        assertTrue(service.quality.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length >= 3 })
        store.put("decoder","soft")
        service.changeEngine("ijk")
        rendered("IJK HLS",3200)
        assertNotNull(service.ijk)
        start(movie("dash.mpd"))
        rendered("DASH uses EXO")
        assertNotNull(service.exo)
        start(movie("song.mp3"))
        await("MP3") { service.ijk != null && player.currentPosition > 1500 && player.isPlaying }
        report("IJK MP3 at=${player.currentPosition}")
        service.changeEngine("exo")
        await("EXO MP3") { service.exo != null && player.currentPosition > 3000 && player.isPlaying }
        assertTrue(service.exo!!.audioDecoderCounters!!.renderedOutputBufferCount > 0)
    }

    @Test fun ijkRejectsUntrustedHls() = runPlayer {
        store.put("engine","ijk")
        val fixture = withContext(Dispatchers.IO) { LoopbackTls() }
        fixture.use {
            withContext(Dispatchers.IO) { fixture.controlHandshake() }
            await("trusted control") { fixture.negotiated.get()==1 }
            for (url in listOf(fixture.direct,fixture.nested)) {
                val n = fixture.attempts.get()
                start(Playback(singleFilm("TLS",url,"ephemeral:test")))
                await("untrusted certificate",25000) { service.failure.isNotEmpty() }
                assertNotNull(service.ijk)
                assertTrue(fixture.attempts.get()>n)
                assertEquals(1,fixture.negotiated.get())
                assertFalse(player.playWhenReady && player.isPlaying)
                if (url==fixture.nested) assertTrue(fixture.playlists.get()>0)
                report("IJK rejected untrusted " + if(url==fixture.nested) "HLS segment" else "manifest")
            }
        }
    }

    @Test fun replaceWhileWaitingForVideoSurface() = runPlayer {
        store.put("engine","ijk")
        store.put("decoder","soft")
        start(movie("cinema.mp4"))
        rendered("Initial native output")
        val selected = movie("cinema.mp4").copy(start=4300L)
        // Switch to a fresh EXO and replace its item before Compose can attach the new view.
        service.changeEngine("exo")
        assertEquals(Player.STATE_IDLE,player.playbackState)
        activity.model.playback = selected
        service.open(selected,playNow=false)
        assertEquals(Player.STATE_IDLE,player.playbackState)
        await("second selection starts paused") {
            player.playbackState==Player.STATE_READY && !player.playWhenReady &&
                (service.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>0
        }
        delay(1450)
        val view = checkNotNull(ChartProbe.output(activity.window.decorView))
        val shades = ChartProbe.colors(view)
        assertTrue("Selected frame is black",shades>=5)
        assertTrue(abs(player.currentPosition-4300L)<140L)
        assertFalse(player.playWhenReady)
        assertSame(selected,service.current)
        player.play()
        rendered("Resumed only selected video",4950L)
        service.changeEngine("ijk")
        rendered("Native output after resume",5350L)
        service.changeEngine("exo")
        assertEquals(Player.STATE_IDLE,player.playbackState)
        val last = service
        activity.model.run {
            playback=null
            playingVisible=false
            back()
        }
        last.end()
        delay(1450)
        assertNotEquals(Screen.Player,activity.model.screen)
        assertNull(last.current)
        assertTrue(PlaybackService.instance.value?.current==null)
        report("Replacement held at 4300ms with $shades colours. Exit cancelled pending output.")
    }

    @Test fun replacingPendingNativeSurfaceDoesNotRestartOldSelection() = runPlayer {
        start(movie("cinema.mp4"))
        rendered("Initial EXO")
        val active = service
        val selected = movie("cinema.mp4").copy(start=5200)
        active.changeEngine("ijk")
        val first = checkNotNull(active.ijk)
        // Neither surface callback nor timeout can run until this block yields.
        activity.model.playback = selected
        active.open(selected,playNow=false)
        assertSame(first,active.ijk)
        await("IJK replacement prepared paused") {
            player.playbackState == Player.STATE_READY && !player.playWhenReady
        }
        delay(1450)
        assertSame(selected,active.current)
        assertFalse(player.playWhenReady)
        assertTrue(abs(player.currentPosition-5200L) < 1400)
        player.play()
        rendered("IJK resumed only the replacement",6300L)
        active.changeEngine("exo")
        rendered("Back to EXO",6800L)
        active.changeEngine("ijk")
        activity.model.run {
            playback = null
            playingVisible = false
            back()
        }
        active.end()
        delay(1450)
        assertNull(active.current)
        assertNotEquals(Screen.Player,activity.model.screen)
        assertTrue(PlaybackService.instance.value?.current == null)
        report("IJK pending surface cancelled on replacement and exit")
    }

    @Test fun transientFailureAndCancellation() = runPlayer {
        store.put("weak","true")
        start(movie("cinema.mp4","drop"))
        rendered("After two 503 responses")
        store.put("routes","auto")
        start(movie("cinema.mp4","deny"))
        await("403 is terminal",7000) { service.failure.isNotEmpty() }
        assertNotNull(service.exo)
        start(movie("cinema.mp4","hold"))
        delay(340)
        val chosen = movie("silent.mp4")
        start(chosen)
        rendered("Selection after cancel")
        delay(6900)
        assertEquals(chosen.episode.url,service.current?.episode?.url)
        assertTrue(service.failure.isEmpty() && player.isPlaying)
    }

    @Test fun adaptiveWeakNetwork() = runPlayer {
        store.put("weak","true")
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("mode","shape")
        store.put("decoder",args.getString("decoder","hardware"))
        store.put("routes",args.getString("routes","auto"))
        start(movie("master.m3u8",mode))
        rendered("Weak-network HLS",800,30000)
        val variants = mutableListOf<Int>()
        val started = SystemClock.elapsedRealtime()
        var previous = -1L
        var phase = -1
        var decoder = service.decoderName
        var completed = 0
        var rendered = 0
        while ((SystemClock.elapsedRealtime()-started) < 74000 && player.currentPosition < 73000 && service.failure.isEmpty()) {
            if (service.decoderName != decoder) {
                report("Decoder $decoder to ${service.decoderName} at=${player.currentPosition} ${service.explanation}")
                completed += rendered
                decoder = service.decoderName
                rendered = 0
            }
            rendered = maxOf(rendered,service.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0)
            val seconds = (SystemClock.elapsedRealtime()-started) / 1000
            if (seconds / 5 != previous || phase != player.playbackState) {
                previous = seconds / 5
                phase = player.playbackState
                report("Clock $seconds s position=${player.currentPosition} buffer=${player.totalBufferedDuration} state=$phase play=${player.isPlaying} frames=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} missed=${service.exo?.videoDecoderCounters?.droppedBufferCount} audio=${service.exo?.audioDecoderCounters?.renderedOutputBufferCount}")
            }
            val height = service.exo?.videoFormat?.height ?: 0
            if (height != 0 && variants.lastOrNull() != height) {
                report("ABR at=${player.currentPosition} height=$height bandwidth=${service.estimate} buffer=${player.totalBufferedDuration} stalls=${service.stalls}")
                variants += height
            }
            delay(250)
        }
        report("ABR summary $variants position=${player.currentPosition} stalls=${service.stalls} error=${service.failure}")
        assertTrue(service.failure.isEmpty())
        assertTrue("Insufficient playback",player.currentPosition>53000)
        assertTrue("Insufficient rendered frames across decoders", completed + rendered > 1200)
        if (mode == "shape") assertTrue("No rendition transition", variants.distinct().size>=2)
    }

    @Test fun offlinePlayback() = runPlayer {
        val entry = movie("master.m3u8","offline","test-download")
        Offline.add(context,entry,480)
        var download: Download? = null
        try {
            withTimeout(25000) {
                do {
                    delay(150)
                    download = Offline.list(context).firstOrNull { it.request.uri.toString() == entry.episode.url }
                    assertNotEquals(Download.STATE_FAILED, download?.state)
                } while (download?.state != Download.STATE_COMPLETED)
            }
            report("Offline cached=${download?.bytesDownloaded} tracks=${download?.request?.streamKeys}")
            assertEquals(1,download?.request?.streamKeys?.size)
            assertEquals(1,download?.request?.streamKeys?.first()?.streamIndex)
            delay(10500) // Fixture now refuses every network request for this path.
            val local = Offline.play(checkNotNull(download))
            start(local)
            rendered("Offline HLS")
            assertEquals(480,service.exo?.videoFormat?.height)
            player.seekTo(62300)
            rendered("Offline HLS seek",63400)
        } finally {
            download?.let { Offline.delete(context,it) }
        }
    }

    @Test fun duplicateHlsAddressesKeepIndependentCaches() = runPlayer {
        val first = movie("master.m3u8","normal","first")
        val second = first.copy(film = first.film.copy(site = "second"))
        val a = Offline.downloadId(first)
        val b = Offline.downloadId(second)
        assertNotEquals(a,b)
        val ids = setOf(a,b)
        try {
            Offline.add(context,first,240)
            Offline.add(context,second,240)
            val tasks = withTimeout(30000) {
                var rows: List<Download>
                do {
                    delay(165)
                    rows = Offline.list(context).filter { it.request.id in ids }
                    rows.forEach { assertNotEquals(Download.STATE_FAILED,it.state) }
                } while (rows.size != 2 || rows.any { it.state != Download.STATE_COMPLETED })
                rows
            }
            val actual = Offline.cachedParts(ids)
            val master = first.episode.url
            val expected = withContext(Dispatchers.IO) {
                val variant = java.net.URI(master).resolve("v240.m3u8")
                val playlist = variant.toURL().readText()
                val chunks = playlist.lines().filter { it.endsWith(".ts") }
                assertEquals(50,chunks.size)
                val files = listOf(master,variant.toString()) + chunks.map { variant.resolve(it).toString() }
                val sources = ids.associateWith { Offline.source(context,it) }
                files.associate { address ->
                    val bytes = java.net.URL(address).readBytes()
                    for ((_,factory) in sources) {
                        val request = androidx.media3.datasource.DataSpec(android.net.Uri.parse(address))
                        androidx.media3.datasource.DataSourceInputStream(factory.createDataSource(),request).use { input ->
                            assertArrayEquals("offline ${address.substringAfterLast('/')}",bytes,input.readBytes())
                        }
                    }
                    address.sha256() to bytes.size.toLong()
                }
            }
            report("Progress ${tasks.map { it.bytesDownloaded }} cache ${actual.values.map { it.values.sum() }} verified ${expected.size} resources")
            assertEquals(expected,actual[a])
            assertEquals(expected,actual[b])
            val sizes = Offline.storageRows(context).filter { it.request.id in ids }.map { it.bytesDownloaded }
            assertEquals(listOf(expected.values.sum(),expected.values.sum()),sizes)
            Offline.delete(context,tasks.single { it.request.id == a })
            withTimeout(15000) { while (Offline.list(context).any { it.request.id == a }) delay(100) }
            val retained = Offline.cachedParts(ids)
            assertFalse("Cache still resident after removal",a in retained)
            assertEquals(expected,retained[b])
            val saved = Offline.list(context).single { it.request.id == b }
            start(Offline.play(saved))
            rendered("Second copy after first removed")
            assertEquals(240,service.exo?.videoFormat?.height)
            player.seekTo(85750)
            rendered("Isolated download after seek",87000)
        } finally { Offline.list(context).filter { it.request.id in ids }.forEach { Offline.delete(context,it) } }
    }

    @Test fun batchTransferPauseResume() = runPlayer {
        assumeTrue(Offline.list(context).isEmpty())
        val initial = store.flag("download.unmetered")
        val samples = (1..3).map { movie("cinema.mp4","hold","qa$it") }
        val ids = samples.map(Offline::downloadId)
        try {
            Offline.onlyUnmetered(context,true)
            assertTrue(Offline.get(context).requirements.isUnmeteredNetworkRequired)
            Offline.onlyUnmetered(context,false)
            assertTrue(Offline.get(context).requirements.isStorageNotLowRequired)
            samples.forEach { Offline.add(context,it) }
            withTimeout(7000) {
                while (true) {
                    val rows = Offline.list(context)
                    if (rows.size == 3 && rows.count { it.state == Download.STATE_DOWNLOADING } == 2) break
                    delay(100)
                }
            }
            Offline.pauseAll(context,true)
            withTimeout(4500) { while (Offline.list(context).count { it.state == Download.STATE_STOPPED } != 3) delay(120) }
            report("Three transfers paused before first response")
            Offline.pauseAll(context,false)
            withTimeout(30000) {
                var last = ""
                while (true) {
                    val list = Offline.list(context)
                    val state = list.joinToString { "${it.state}/${it.stopReason}" }
                    if (state != last) {
                        last = state
                        val manager = Offline.get(context)
                        report("Batch states $state paused=${manager.downloadsPaused} unmet=${manager.notMetRequirements}")
                    }
                    if (list.count { it.state == Download.STATE_COMPLETED } == 3) break
                    delay(180)
                }
            }
            report("Three transfers completed after resume")
        } finally {
            Offline.onlyUnmetered(context,initial)
            Offline.list(context).filter { it.request.id in ids }.forEach { Offline.delete(context,it) }
            withTimeout(10000) { while (Offline.list(context).any { it.request.id in ids }) delay(100) }
        }
    }

    @Test fun speedLoopAndSleepRespectTransitions() = runPlayer {
        store.put("next",true)
        val film = Film("test-series","timer","播放计划",lines = listOf(Line("main",
            (1..2).map { Episode("第${it}集",uri("cinema.mp4")) })))
        val timing = EpisodeTiming(intro = 13000,tail = 3000,own = true)
        try {
            timing.save(store,film)
            start(Playback(film))
            rendered("Skip intro",13400,9500)
            player.setPlaybackSpeed(1.25f)
            service.beginBoost()
            await("Boost") { service.boosting && player.playbackParameters.speed == 2f }
            service.endBoost()
            assertEquals(1.25f,player.playbackParameters.speed,.01f)
            val controls = service.viewing
            controls.markA(18200)
            assertTrue(controls.markB(21800))
            player.seekTo(22300)
            await("A-B loop") { player.isPlaying && player.currentPosition in 18200..20700 }
            controls.resetLoop()
            controls.stopAfter(1)
            player.seekTo(player.duration - 2600)
            await("Sleep at credits") { !player.playWhenReady && controls.remaining == 0 }
            assertEquals(0,service.current?.index)
            assertTrue(service.advance(1))
            await("Manual switch") { service.current?.index == 1 && service.playing }
            rendered("Next intro",13200,8500)
            controls.stopIn(1,SystemClock.elapsedRealtime()-61000)
            await("Timer expires") { !player.playWhenReady && controls.minutesLeft == 0 }
            report("Temporary speed, A-B loop, two intros, credits stop and timer passed")
        } finally { EpisodeTiming().save(store,film) }
    }

    @Test fun boundedPrefixAndCacheReplay() = runPlayer {
        check(android.os.Build.FINGERPRINT.contains("sdk") && WarmCache.unmetered(context))
        val sample=movie("cinema.mp4",site="test-series")
        val limit=1024L*1024+12_345
        val options=PlaybackOptions(preload=true)
        suspend fun usage()=withContext(Dispatchers.IO) { WarmCache.bytes(context) }
        val before=usage()
        assertFalse(WarmCache.preload(context,sample,options.copy(weakNetwork=true),limit))
        assertFalse(WarmCache.preload(context,sample.copy(headers=mapOf("Origin" to "https://example.org")),options,limit))
        assertFalse(WarmCache.preload(context,sample,options,8L*1024*1024+1))
        assertEquals(before,usage())
        assertTrue(WarmCache.preload(context,sample,options,limit))
        val stored=usage()-before
        assertEquals(limit,stored)
        assertTrue(WarmCache.preload(context,sample,options,limit))
        assertEquals(before+stored,usage())
        report("prefix requested=$limit actual=$stored replayDelta=${usage()-before-stored}")
    }

    @Test fun endAndAdvance() = runPlayer {
        store.put("next","true")
        store.put("preload","true")
        store.put("routes","auto")
        val episodes = (1..2).map { Episode("第${it}集",uri("cinema.mp4")) }
        val film = Film("test-series","fixture","连播检查",lines = listOf(Line("main",episodes)))
        start(Playback(film,start=108000))
        rendered("Near end",108600)
        await("next episode",20000) { service.current?.index == 1 && player.currentPosition > 600 && player.isPlaying }
        rendered("Next episode")
        player.seekTo(player.duration-2000)
        await("end") { service.ended }
        assertEquals(1,service.current?.index)
        assertEquals(Player.STATE_ENDED,player.playbackState)
    }
}
