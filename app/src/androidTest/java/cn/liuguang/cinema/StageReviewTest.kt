@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt in only on a clean emulator. A visual review records actual surfaces, never release data. */
class StageReviewTest {
    @Test fun phoneStages() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("review") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug") && android.os.Build.FINGERPRINT.contains("sdk"))
        val output = File(checkNotNull(app.getExternalFilesDir(null)),"review").apply { mkdirs() }
        val themes = listOf("classicLight","classicDark","summerLight","summerNight").filter {
            args.getString("palette","all") in listOf("all",it)
        }
        require(themes.isNotEmpty())
        val pages = args.getString("pages","empty,catalog,detail,live,library,mine,player,land").split(',')
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var host: MainActivity
            scenario.onActivity { host = it }
            val model = host.model
            runBlocking(Dispatchers.Main) {
                suspend fun waitUntil(label: String, block: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime()+18000
                    while (!block()) {
                        check(SystemClock.elapsedRealtime() < until) { "Timed out at $label in ${model.screen}" }
                        delay(60)
                    }
                }
                suspend fun photo(theme: String, label: String) {
                    if (label !in pages) return
                    val began = SystemClock.elapsedRealtime()
                    delay(when (label) {
                        "initial" -> 180L
                        "tvEpisodes" -> 580L
                        "catalog","live","land","empty","liveEmpty","liveOnly" -> 1250L
                        "library","mine" -> 1820L
                        else -> 1050L
                    })
                    val afterDelay = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.IO) { runner.waitForIdleSync() }
                    val idle = SystemClock.elapsedRealtime()
                    if (!host.hasWindowFocus()) {
                        withContext(Dispatchers.IO) {
                            File(output,"window-$label.png").outputStream().use { stream ->
                                runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                                    try { bitmap.compress(Bitmap.CompressFormat.PNG,100,stream) } finally { bitmap.recycle() }
                                }
                            }
                        }
                        waitUntil("window $label") { host.hasWindowFocus() }
                    }
                    check(!host.isFinishing)
                    val inset = androidx.core.view.ViewCompat.getRootWindowInsets(host.window.decorView)
                    val cut = inset?.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                    val bars = inset?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    runner.sendStatus(0,android.os.Bundle().apply {
                        putString("stream","\nQA $theme $label window=${host.window.decorView.width}x${host.window.decorView.height} cut=$cut bars=$bars\n")
                    })
                    if ("noPixels" in pages && label!="tvEpisodes") {
                        delay(440)
                        return
                    }
                    val chart = if(label=="player" || label=="land") {
                        val root = host.window.decorView
                        val view = checkNotNull(ChartProbe.output(root))
                        val bounds = android.graphics.Rect()
                        check(view.getGlobalVisibleRect(bounds))
                        val service = checkNotNull(PlaybackService.instance.value)
                        val shutter = root.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_shutter)
                        val n = ChartProbe.colors(view)
                        runner.sendStatus(0,android.os.Bundle().apply {
                            putString("stream","\nQA $label ${view.javaClass.simpleName} rect=$bounds colors=$n shutter=${shutter?.isShown} presented=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} position=${service.player.currentPosition}\n")
                        })
                        bounds
                    } else null
                    withContext(Dispatchers.IO) {
                        val bitmap = checkNotNull(runner.uiAutomation.takeScreenshot())
                        val pixels = SystemClock.elapsedRealtime()
                        try {
                            assertTrue(bitmap.width > 200 && bitmap.height > 200)
                            if(chart!=null) {
                                val bright = ChartProbe.brightPixels(bitmap,chart)
                                runner.sendStatus(0,android.os.Bundle().apply { putString("stream","\nQA $label composite saturated=$bright of 576\n") })
                                if (bright<45) {
                                    File(output,"$theme-$label-failure.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
                                    fail("Missing video on $label")
                                }
                            }
                            if ("tabletWide" in pages) {
                                assertTrue("expected tablet width",bitmap.width / host.resources.displayMetrics.density >= 840f)
                                assertTrue("expected landscape tablet",bitmap.width > bitmap.height)
                            } else if (label == "land" || label == "musicWide") assertTrue(bitmap.width > bitmap.height)
                            else assertTrue(bitmap.height > bitmap.width)
                            if ("raw" in pages && label!="tvEpisodes") delay(255)
                            else File(output,"$theme-$label.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
                            if (label=="tvEpisodes" || label=="player") {
                                runner.sendStatus(0,android.os.Bundle().apply {
                                    putString("stream","\nQA $label settle=${afterDelay-began}ms idle=${idle-afterDelay}ms pixels=${pixels-idle}ms png=${SystemClock.elapsedRealtime()-pixels}ms\n")
                                })
                            }
                        } finally { bitmap.recycle() }
                    }
                }
                waitUntil("startup") { model.ready }
                model.layoutMode = if ("television" in pages) LayoutMode.Tv else LayoutMode.read(args.getString("layout").orEmpty())
                val vault = model.store
                check(model.catalog.entries.value.isEmpty() && vault.array("history").length() == 0 &&
                    vault.array("favorites").length() == 0 && !vault.flag("link.enabled")) { "Use a fresh disposable profile" }
                vault.put("private",true)
                vault.put("decoder","soft")
                vault.put("backgroundMode","pause")
                val origin = "http://10.0.2.2:41792/box.json"
                try {
                    for (theme in themes) {
                        model.appearance = theme
                        assertNull(model.selected)
                        photo(theme,"empty")
                        if ("liveEmpty" in pages) { model.go(Screen.Live); photo(theme,"liveEmpty"); model.go(Screen.Home) }
                        if ("library" in pages) { model.go(Screen.Library); photo(theme,"library"); model.go(Screen.Home) }
                        if ("mine" in pages) { model.go(Screen.Mine); photo(theme,"mine"); model.go(Screen.Home) }
                    }
                    if ("liveOnly" in pages) {
                        model.importSource("file:live-test","""{"name":"直播仓","lives":[{"name":"频道","url":"http://10.0.2.2:41792/live.m3u"}]}""")
                        waitUntil("live only") { !model.busy && model.catalog.entries.value.size == 1 && !model.page.loading }
                        assertNull(model.selected)
                        val live = model.catalog.entries.value.single()
                        assertTrue(live.sites.isEmpty())
                        model.message = ""
                        for (theme in themes) { model.appearance = theme; photo(theme,"liveOnly") }
                        model.remove(live)
                        waitUntil("remove") { model.catalog.entries.value.isEmpty() }
                        model.message = ""
                    }
                    model.importSource(origin)
                    waitUntil("catalog") { model.selected?.key == "local-0" && model.page.current.films.size >= 12 && !model.page.loading }
                    assertEquals((1..12).map(Int::toString), model.page.current.films.take(12).map { it.id })
                    assertTrue(model.page.problem.isBlank())
                    assertEquals(model.page.current.films.size,model.page.current.films.distinctBy { it.identity }.size)
                    model.message = ""
                    val movie = model.page.current.films.first()
                    for (theme in themes) {
                        model.appearance = theme
                        model.go(Screen.Home)
                        photo(theme,"initial")
                        if ("catalog" in pages && "covers" in pages) {
                            val started = SystemClock.elapsedRealtime()
                            val cache = coil3.SingletonImageLoader.get(app).memoryCache
                            waitUntil("first poster in memory") { cache?.keys?.any { it.key == movie.picture } == true }
                            runner.sendStatus(0,android.os.Bundle().apply {
                                putString("stream","\nQA first poster memory wait=${SystemClock.elapsedRealtime()-started}ms\n")
                            })
                        }
                        photo(theme,"catalog")
                        if ("detail" in pages) {
                            model.open(movie)
                            waitUntil("detail") { model.detail?.film?.lines?.size == 3 && model.detail?.loading == false }
                            photo(theme,"detail")
                            model.back()
                        }
                        if ("live" in pages) { model.go(Screen.Live); photo(theme,"live") }
                        if ("search" in pages) { model.go(Screen.Search); photo(theme,"search"); model.back() }
                        for ((page,screen) in listOf("data" to Screen.Data, "playback" to Screen.PlayerSettings,
                            "channel" to Screen.Channel, "settings" to Screen.Settings, "cloud" to Screen.Cloud,
                            "server" to Screen.Server,
                            "captions" to Screen.Caption, "widgets" to Screen.Widgets, "cast" to Screen.Cast,
                            "downloads" to Screen.Downloads, "about" to Screen.About)) {
                            if (page in pages) { model.go(screen); photo(theme,page); model.back() }
                        }
                        if ("link" in pages) { model.go(Screen.Link); photo(theme,"link"); model.back() }
                        if ("sources" in pages) { model.go(Screen.Sources); photo(theme,"sources"); model.back() }
                    }
                    if ("results" in pages) {
                        model.go(Screen.Home)
                        model.searchFor("灯塔")
                        waitUntil("aggregate") { !model.search.loading && model.search.results.isNotEmpty() }
                        for (theme in themes) { model.appearance = theme; photo(theme,"results") }
                        model.back()
                    }
                    if (pages.any { it in listOf("music","musicWide","mini") }) {
                        model.go(Screen.Library)
                        val sample = withContext(Dispatchers.IO) {
                            java.net.URI("http://10.0.2.2:41791/normal/soundv29/song.mp3").toURL().readBytes()
                        }
                        val songs = listOf("夜航电台","风过十里","海岸公路").mapIndexed { i, title ->
                            val f = File(app.cacheDir,"qaSound$i.mp3").apply { writeBytes(sample) }
                            Film("local",android.net.Uri.fromFile(f).toString(),title,remark = "音乐",actor = "流光原声",
                                lyrics = "[00:00.00]灯塔守着远方的小岛\n[00:07.50]海风带来了你的消息\n[00:16.00]夜空有一束微光")
                        }
                        model.playMusic(songs,songs[0])
                        waitUntil("music start") { PlaybackService.instance.value?.player?.isPlaying == true }
                        val music = checkNotNull(PlaybackService.instance.value)
                        music.player.pause()
                        for (theme in themes) { model.appearance = theme; photo(theme,"music") }
                        if ("musicWide" in pages) {
                            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            waitUntil("music rotate") { host.window.decorView.width > host.window.decorView.height }
                            for (theme in themes) { model.appearance = theme; photo(theme,"musicWide") }
                            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            waitUntil("portrait") { host.window.decorView.width < host.window.decorView.height }
                        }
                        model.playingVisible = false
                        model.back()
                        for (theme in themes) { model.appearance = theme; photo(theme,"mini") }
                        music.end()
                        model.playback = null
                        model.go(Screen.Home)
                    }
                    if ("player" in pages || "land" in pages || "tvEpisodes" in pages) {
                        model.go(Screen.Home)
                        val timeline = if ("traceOutput" in pages) OutputEvents(host.window.decorView) else null
                        val opened = SystemClock.elapsedRealtime()
                        model.open(movie,playNow = true)
                        waitUntil("first decoded frame") {
                            PlaybackService.instance.value?.run {
                                current?.film?.identity==movie.identity && (exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>0 &&
                                    player.videoSize.width>0 && player.isPlaying && !buffering
                            } == true
                        }
                        runner.sendStatus(0,android.os.Bundle().apply {
                            putString("stream","\nQA first frame observed by ${SystemClock.elapsedRealtime()-opened}ms\n")
                        })
                        waitUntil("video output") { PlaybackService.instance.value?.player?.let { it.isPlaying && it.currentPosition >= 500L } == true }
                        val service = checkNotNull(PlaybackService.instance.value)
                        if ("playingSample" in pages) {
                            for (min in listOf(500L,1100L,2000L,3200L)) {
                                waitUntil("playing $min") { service.player.currentPosition >= min }
                                val frame = checkNotNull(ChartProbe.output(host.window.decorView))
                                val colors = ChartProbe.colors(frame)
                                runner.sendStatus(0,android.os.Bundle().apply {
                                    putString("stream","\nQA playing pos=${service.player.currentPosition} renders=${service.exo?.videoDecoderCounters?.renderedOutputBufferCount} colors=$colors\n")
                                })
                            }
                        }
                        timeline?.record("pause")
                        service.player.pause()
                        if (timeline!=null) {
                            delay(560)
                            runner.sendStatus(0,android.os.Bundle().apply {
                                putString("stream","\nQA timeline ${timeline.finish()}\n")
                            })
                        }
                        for (theme in themes) {
                            model.appearance = theme
                            photo(theme,"player")
                            if ("tvEpisodes" in pages) {
                                suspend fun key(code:Int) {
                                    withContext(Dispatchers.IO) {
                                        runner.sendKeyDownUpSync(code)
                                        runner.waitForIdleSync()
                                    }
                                }
                                if ("player" !in pages) delay(1470)
                                val main = android.os.Looper.getMainLooper().thread
                                val metrics = java.util.concurrent.ConcurrentLinkedQueue<String>()
                                val frames = android.view.Window.OnFrameMetricsAvailableListener { _, m, dropped ->
                                    fun ms(id:Int) = m.getMetric(id) / 1_000_000
                                    metrics.add("time=${SystemClock.elapsedRealtime()} total=${ms(android.view.FrameMetrics.TOTAL_DURATION)} draw=${ms(android.view.FrameMetrics.DRAW_DURATION)} sync=${ms(android.view.FrameMetrics.SYNC_DURATION)} command=${ms(android.view.FrameMetrics.COMMAND_ISSUE_DURATION)} swap=${ms(android.view.FrameMetrics.SWAP_BUFFERS_DURATION)} dropped=$dropped")
                                }
                                if ("measure" in pages) host.window.addOnFrameMetricsAvailableListener(frames,android.os.Handler(android.os.Looper.getMainLooper()))
                                val samples = launch(Dispatchers.Default) {
                                    if ("measure" in pages) {
                                        val begin = SystemClock.elapsedRealtime()
                                        val rows = ArrayList<Pair<Long,String>>()
                                        try {
                                            while (isActive && rows.size<130) {
                                                delay(45L)
                                                val capture = main.stackTrace
                                                val summary = capture.take(8).joinToString(" "){ it.className.substringAfterLast('.') + "." + it.methodName }
                                                val code = capture.firstOrNull { it.className.startsWith("cn.liuguang.cinema") }
                                                rows.add(SystemClock.elapsedRealtime()-begin to summary + " " + (code?.toString() ?: ""))
                                            }
                                        } finally {
                                            File(output,"timing.txt").printWriter().use { stream ->
                                                for ((time,stack) in rows) stream.println("$time $stack")
                                            }
                                        }
                                    }
                                }
                                val started = SystemClock.elapsedRealtime()
                                key(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
                                val dispatched = SystemClock.elapsedRealtime()
                                photo(theme,"tvEpisodes")
                                samples.cancelAndJoin()
                                if ("measure" in pages) {
                                    host.window.removeOnFrameMetricsAvailableListener(frames)
                                    withContext(Dispatchers.IO) {
                                        File(output,"frames.txt").writeText(metrics.joinToString("\n"))
                                    }
                                }
                                runner.sendStatus(0,android.os.Bundle().apply {
                                    putString("stream","\nQA episodes key delivery=${dispatched-started}ms with capture=${SystemClock.elapsedRealtime()-started}ms\n")
                                })
                                key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
                                photo(theme,"tvPage")
                                key(android.view.KeyEvent.KEYCODE_BACK)
                                delay(300)
                                check(model.screen == Screen.Player)
                                key(android.view.KeyEvent.KEYCODE_MENU)
                                photo(theme,"tvMenu")
                                key(android.view.KeyEvent.KEYCODE_BACK)
                                delay(300)
                                check(model.screen == Screen.Player)
                            }
                        }
                        if ("land" in pages) {
                            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            waitUntil("rotate") { host.window.decorView.width > host.window.decorView.height }
                            for (theme in themes) {
                                model.appearance = theme
                                photo(theme,"land")
                            }
                            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                        service.end()
                    }
                } finally {
                    model.go(Screen.Home)
                    model.catalog.entries.value.firstOrNull { it.origin == origin }?.let { model.catalog.remove(it) }
                    vault.put("private",null)
                    vault.put("decoder",null)
                    vault.put("backgroundMode",null)
                    vault.flush()
                }
            }
        }
    }
}
