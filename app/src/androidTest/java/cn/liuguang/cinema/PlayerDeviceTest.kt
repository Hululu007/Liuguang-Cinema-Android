package cn.liuguang.cinema

import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
    private fun uri(file: String, mode: String = "normal"): String {
        val physical = InstrumentationRegistry.getArguments().getString("physicalQa") == "1"
        val host = if (physical) "127.0.0.1" else "10.0.2.2"
        return "http://$host:41791/$mode/${UUID.randomUUID().toString().take(8)}/$file"
    }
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
        if (InstrumentationRegistry.getArguments().getString("physicalQa") == "1") service.player.volume = 0f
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
            "intro" to "0","outro" to "0",HlsPlayback.KEY to "true",EpisodeTiming.MASTER to "true",EpisodeTiming.DEFAULT to "",
            "musicOrder" to "Sequence","faceDown" to "false","mix" to "true","tunnel" to "false","aac" to "true")
        val snapshot = PlaybackTestSettings()
        try {
            settings.forEach { (k,v) -> snapshot.remember(store,k); store.put(k,v) }
            fun exercise() {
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
            if (InstrumentationRegistry.getArguments().getString("physicalQa") == "1") {
                check(context.packageName == "cn.liuguang.cinema.qa.debug" ||
                    context.packageName in setOf("cn.liuguang.cinema.inventoryqa.debug","cn.liuguang.cinema.transportqa.debug") &&
                        Account.read(store).isEmpty() && store.string("bili.session").isBlank() && !store.flag("link.enabled"))
                report("foreground-request")
                context.startActivity(android.content.Intent(context,MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                runBlocking(Dispatchers.Main) {
                    await("resumed guest",25_000) {
                        val host = monitor.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                            .filterIsInstance<MainActivity>().firstOrNull { it.hasWindowFocus() && it.model.ready }
                        if (host != null) activity = host
                        host != null
                    }
                }
                report("foreground-ready")
                exercise()
            } else ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity = it }
                exercise()
            }
        } finally {
            snapshot.restore()
            runBlocking { store.flush() }
        }
    }

    @Test fun davBuffersAndSeeks() = runPlayer {
        val prefs = PlaybackTestSettings()
        val reserves = mutableListOf<Long>()
        try {
            for ((accelerate, multiple) in listOf(false to 1, true to 1, true to 4)) {
                prefs.set(store, "buffer" to multiple, CloudSettings.ACCEL to accelerate,
                    CloudSettings.THREADS to 3, CloudSettings.CHUNK to 2)
                val account = Account(Provider.DAV,"本机播放验证",uri("cinema.mp4","dav").substringBeforeLast('/'),"cinema","qa")
                val file = Servers.folder(account).items.single()
                assertTrue(file.size > 20L * 1024 * 1024)
                val play = Servers.play(account,file,store)
                val before = SystemClock.elapsedRealtime()
                start(play)
                await("DAV first frame") {
                    service.playing && (service.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
                }
                val first = SystemClock.elapsedRealtime() - before
                assertEquals(multiple,service.options.multiplier)
                assertEquals(BufferPlan.choose(context,service.options,false).min,service.plan.min)
                await("DAV continuous",20000) {
                    player.currentPosition > 6200 && (service.exo?.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > 100
                }
                val reserve = player.totalBufferedDuration
                val stalls = service.stalls
                reserves += reserve
                val mode = service.davReadAhead
                val startSeek = SystemClock.elapsedRealtime()
                val frames = requireNotNull(service.exo?.videoDecoderCounters).renderedOutputBufferCount
                player.seekTo(97_000)
                await("DAV seek",15000) {
                    service.playing && player.currentPosition >= 97_300 &&
                        (service.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > frames + 3
                }
                val seek = SystemClock.elapsedRealtime()-startSeek
                val stats = org.json.JSONObject(Net.read(account.url+"/stats",
                    mapOf("Authorization" to okhttp3.Credentials.basic(account.login,account.secret)),limit=4096).text())
                val peak = stats.getInt("peak")
                val slices = stats.getInt("slices")
                report("dav accelerated=$accelerate multiple=$multiple firstMs=$first seekMs=$seek reserveMs=$reserve " +
                    "stalls=$stalls connections=$peak slices=$slices bytes=${stats.getLong("bytes")} video=$frames")
                if (accelerate) {
                    assertTrue(mode.contains("并行"))
                    assertTrue(peak >= 2 && slices >= 5)
                } else {
                    assertEquals("直接读取",mode)
                    assertEquals(0,slices)
                }
            }
            assertTrue("Higher DAV target did not extend the playable window: $reserves",reserves[2] > reserves[1] + 3000L)
        } finally { prefs.restore() }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun inAppVideoAndPerEpisodeComments() = runPlayer {
        val model=activity.model
        fun find(root: android.view.View, type: Class<*>): android.view.View? {
            if (type.isInstance(root)) return root
            if (root is android.view.ViewGroup) {
                for (i in 0 until root.childCount) find(root.getChildAt(i),type)?.let { return it }
            }
            return null
        }
        fun video()=find(activity.window.decorView,androidx.media3.ui.PlayerView::class.java)
        fun comments()=find(activity.window.decorView,DanmakuView::class.java)
        fun ink(): Int {
            val view=comments() ?: return 0
            if (view.width<=0 || view.height<=0) return 0
            val image=android.graphics.Bitmap.createBitmap(260,150,android.graphics.Bitmap.Config.ARGB_8888)
            val canvas=android.graphics.Canvas(image)
            canvas.scale(260f/view.width,150f/view.height)
            view.draw(canvas)
            var amount=0
            for (x in 0 until 260) for (y in 0 until 150) if (image.getPixel(x,y) ushr 24>10) amount++
            image.recycle()
            return amount
        }
        val labels=listOf("返回播放页","重试小窗播放","暂停小窗","继续小窗播放","关闭小窗并结束播放")
        val tags=setOf("inline-restore","inline-toggle","inline-close")
        fun bits(visible:Set<String>)=labels.joinToString("") { if (it in visible) "1" else "0" }
        fun controls():List<SemanticsNode> {
            val host=find(activity.window.decorView,ViewRootForTest::class.java) as? ViewRootForTest ?: return emptyList()
            val result=mutableListOf<SemanticsNode>()
            fun collect(node:SemanticsNode) {
                val config=node.config
                if (config.getOrNull(SemanticsProperties.TestTag) in tags &&
                    SemanticsActions.OnClick in config && SemanticsProperties.Disabled !in config &&
                    !node.boundsInWindow.isEmpty) result.add(node)
                else node.children.forEach(::collect)
            }
            collect(host.semanticsOwner.rootSemanticsNode)
            return result
        }
        fun SemanticsNode.name()=config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()
        suspend fun diagnose() {
            // Compare the virtual accessibility tree with the live Compose tree.
            // findAccessibilityNodeInfosByText does not search the same properties.
            val observed=withContext(Dispatchers.IO) {
                val root=runner.uiAutomation.rootInActiveWindow ?: return@withContext "absent"
                if (root.packageName?.toString()!=context.packageName) return@withContext "background"
                val cached=mutableSetOf<String>()
                val refreshed=mutableSetOf<String>()
                fun scan(node:android.view.accessibility.AccessibilityNodeInfo) {
                    if (node.packageName?.toString()!=context.packageName) return
                    val label=node.contentDescription?.toString()
                    if (label!=null && label in labels) {
                        if (node.isClickable && node.isVisibleToUser) cached.add(label)
                        if (node.refresh() && node.isClickable && node.isVisibleToUser)
                            node.contentDescription?.toString()?.let(refreshed::add)
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(::scan)
                }
                scan(root)
                "${bits(cached)} refreshed=${bits(refreshed)}"
            }
            report("inline accessibility=$observed compose=${bits(controls().mapNotNull { it.name() }.toSet())} " +
                "focus=${activity.hasWindowFocus()} pip=${activity.inPip} screen=${model.screen.name} " +
                "inline=${model.playingVisible} requested=${PlaybackService.instance.value?.player?.playWhenReady}")
        }
        suspend fun click(id:String,description:String) {
            // Use the same real-time window coordinates and touch path as NavigationDeviceTest.
            // Never activate a parent, a stale pause button, or the player API directly.
            fun target()=controls().singleOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag)=="inline-$id" && it.name()==description
            }?.boundsInWindow?.center
            val ready=withTimeoutOrNull(6000) {
                while (!activity.hasWindowFocus() || target()==null) delay(60)
                true
            }
            if (ready!=true || id=="toggle") diagnose()
            assertTrue(description,ready==true)
            val point=requireNotNull(target()) { description }
            val window=activity.window.decorView
            check(activity.hasWindowFocus() && point.x in 0f..window.width.toFloat() && point.y in 0f..window.height.toFloat())
            val down=SystemClock.uptimeMillis()
            fun touch(action:Int) {
                val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,point.x,point.y,0)
                event.source=InputDevice.SOURCE_TOUCHSCREEN
                try { assertTrue(description,activity.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN)
            delay(62)
            touch(MotionEvent.ACTION_UP)
        }
        val before=listOf("danmaku","dm.auto","dm.special","dm.source","player.inline").associateWith { store.string(it) }
        try {
            store.put("player.inline",null)
            store.put("dm.auto",false) // A stale setting from the previous release must not disable the new master.
            store.put("dm.special",true)
            store.put("dm.source","auto")
            store.put("danmaku",true)
            fun payload(label:String)="<i>"+(0..50 step 3).joinToString("") {
                """<d p="$it,7,25,16777215,0">[0.1,0.2,"1-0.9",4,"$label",12,0,0.8,0.7,3000,100]</d>"""
            }+"</i>"
            val film=Film("ephemeral:test","windowId","小窗测试",lines=listOf(Line("测试",
                listOf(Episode("第01集",uri("cinema.mp4")),Episode("第02集",uri("cinema.mp4"))))))
            val first=Playback(film,danmaku=payload("第一集显示"))
            start(first)
            rendered("inline-before")
            await("first special rendered",5500) { ink()>5 }
            val active=service.player
            val full=requireNotNull(video())
            val width=full.width
            val pos=active.currentPosition
            val frames=service.exo!!.videoDecoderCounters!!.renderedOutputBufferCount
            model.go(Screen.PlayerSettings)
            await("settings mini") { model.screen==Screen.PlayerSettings && video()===full && full.width in 1 until width && comments()==null }
            await("mini clock") { active.currentPosition>pos+800 && service.exo!!.videoDecoderCounters!!.renderedOutputBufferCount>frames+2 }
            val small=full.width
            click("toggle","暂停小窗")
            await("mini pause") { !active.playWhenReady && !active.isPlaying }
            val paused=active.currentPosition
            val pausedFrames=service.exo!!.videoDecoderCounters!!.renderedOutputBufferCount
            click("toggle","继续小窗播放")
            await("mini resume") {
                active.isPlaying && active.currentPosition>paused &&
                    service.exo!!.videoDecoderCounters!!.renderedOutputBufferCount>pausedFrames
            }
            assertTrue(model.screen==Screen.PlayerSettings && video()===full && full.width==small)
            click("restore","返回播放页")
            await("return to same player") { model.screen==Screen.Player && video()===full && full.width==width && ink()>5 }
            assertSame(active,service.player)
            assertEquals(1,model.stack.count { it==Screen.Player })
            assertTrue(active.currentPosition>pos)
            report("inline sameSurface=true width=$width mini=$small before=$pos after=${active.currentPosition} pauseReturn=true")
            store.put("danmaku",false)
            await("danmaku disabled") { comments()==null }
            start(first.copy(index=1,danmaku=payload("第二集显示")))
            rendered("inline-second")
            assertNull(comments())
            store.put("danmaku",true)
            await("second special rendered",5000) { ink()>5 }
            activity.onBackPressedDispatcher.onBackPressed()
            await("back to mini",5000) { model.screen!=Screen.Player && video()!=null && active.playWhenReady }
            click("close","关闭小窗并结束播放")
            await("inline closed") { model.playback==null && video()==null && PlaybackService.instance.value?.current==null }
            assertFalse(Screen.Player in model.stack)
            store.put("player.inline",false)
            start(first)
            rendered("inline-opt-out")
            model.go(Screen.Caption)
            await("mini disabled") { video()==null && PlaybackService.instance.value?.player?.playWhenReady!=true }
            model.back()
            await("player still available") { model.screen==Screen.Player && video()!=null }
            model.endVideo()
            await("opt-out closed") { Screen.Player !in model.stack && video()==null && PlaybackService.instance.value?.current==null }
            report("inline close=true disabled=true specialOnSecond=true")
        } finally { before.forEach { (key,value) -> store.put(key,value) } }
    }

    @Test fun subtitlesFollowEpisodeAndInlineWindow() = runPlayer {
        val model=activity.model
        val ui=runner.uiAutomation
        fun visible(node:android.view.accessibility.AccessibilityNodeInfo,word:String):Boolean {
            if (node.packageName!=context.packageName) return false
            if (node.isVisibleToUser && node.text?.toString()?.contains(word)==true) return true
            return (0 until node.childCount).any { node.getChild(it)?.let { child -> visible(child,word) }==true }
        }
        suspend fun assertCaption(word:String) {
            val found=withContext(Dispatchers.IO) {
                withTimeoutOrNull(5000L) {
                    while (ui.rootInActiveWindow?.let { visible(it,word) }!=true) delay(110L)
                    true
                }
            }
            val now=model.subtitleTiming.stamp(player.currentPosition)
            val correct=model.activeCaptions?.active(now)?.contains(word)==true
            report("caption screen=${model.screen} clock=$now owner=$correct visible=${found==true}")
            assertTrue("subtitle not visible: $word on ${model.screen}",found==true)
        }
        val film=Film("ephemeral:test","caption-${UUID.randomUUID()}","字幕测试",lines=listOf(
            Line("测试",listOf(Episode("第一集",uri("cinema.mp4")),Episode("第二集",uri("cinema.mp4"))))))
        val srt="1\n00:00:00,000 --> 00:00:08,000\n窗外的星光\n\n2\n00:00:08,000 --> 00:01:00,000\n在海面闪烁\n\n"
        val first=Playback(film,subtitle=srt)
        val saved="subtitle."+first.historyKey
        val before=listOf("subtitleAuto","subSize","subAlpha","subTone","player.inline","danmaku",saved)
            .associateWith { store.string(it) }
        try {
            store.put("player.inline",true)
            store.put("danmaku",false)
            store.put("subtitleAuto",true)
            start(first)
            rendered("caption first")
            val active=player
            player.pause()
            await("subtitle loaded") { model.activeCaptions?.cues?.size==2 }
            assertCaption("窗外的星光")
            model.subtitleTiming=SubtitleTiming(-9000,1.04f)
            assertCaption("在海面闪烁")
            player.play()
            model.go(Screen.Caption)
            await("caption settings") { model.screen==Screen.Caption && active.isPlaying }
            store.put("subSize",20.75f)
            store.put("subTone",2)
            store.put("subAlpha",.86f)
            assertCaption("在海面闪烁")
            assertSame(active,player)
            store.put(saved,"1\n00:00:00,000 --> 00:01:00,000\n本集已校正\n")
            assertCaption("本集已校正")
            assertEquals(SubtitleTiming(),model.subtitleTiming)
            model.returnToPlayer()
            await("back from captions") { model.screen==Screen.Player && active.isPlaying }
            assertCaption("本集已校正")
            store.put(saved,null)
            await("restored provided captions") { model.activeCaptions?.cues?.size==2 }
            store.put("subtitleAuto",false)
            await("disabled provided captions") { model.activeCaptions==null }
            start(first.selectEpisode(0,1).copy(subtitle=srt.replace("窗外的星光","另一集的海浪")))
            rendered("caption next")
            assertNull(model.activeCaptions)
            store.put("subtitleAuto",true)
            assertCaption("另一集的海浪")
            assertTrue(model.activeCaptions?.key==service.current?.captionKey)
            assertEquals(SubtitleTiming(),model.subtitleTiming)
            report("caption visible=true speedAndDelay=true smallWindow=true savedPriority=true nextEpisode=true")
        } finally { before.forEach { (name,value) -> store.put(name,value) } }
    }

    @Test fun castInPlayer() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hfr") == "1")
        check(context.packageName == "cn.liuguang.cinema.qa.debug")
        runPlayer {
            val uri = "http://127.0.0.1:41793/normal/casttest/v720.m3u8"
            start(Playback(singleFilm("投屏测试",uri,"ephemeral:test")))
            val engine = requireNotNull(service.exo)
            engine.volume = 0f
            rendered("cast",150L)
            val start = engine.currentPosition
            suspend fun press(label: String) = withContext(Dispatchers.IO) {
                val ui = runner.uiAutomation
                fun click(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
                    if (node.packageName != context.packageName) return false
                    if (node.contentDescription?.toString() == label && node.isVisibleToUser) {
                        var parent: android.view.accessibility.AccessibilityNodeInfo? = node
                        while (parent != null && parent.packageName == context.packageName) {
                            if (parent.isClickable) return parent.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                            parent = parent.parent
                        }
                    }
                    return (0 until node.childCount).any { node.getChild(it)?.let(::click) == true }
                }
                await("open $label",3500) { ui.rootInActiveWindow?.let(::click) == true }
            }
            press("投屏")
            delay(1050)
            check(activity.model.screen == Screen.Player)
            check(engine === service.exo && engine.currentPosition - start > 550)
            val at = engine.currentPosition
            press("关闭面板")
            delay(680)
            check(activity.model.screen == Screen.Player)
            check(engine === service.exo && engine.currentPosition - at > 300)
            report("cast overlay samePlayer=true before=$start open=$at closed=${engine.currentPosition}")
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

    @Test fun oneTimeManifestRedirectPreservesTheRelativeSegmentBase() = runPlayer {
        oneTimeRedirect(false)
    }

    @Test fun playlistUnderMp4DoesNotEnterTheProgressiveCache() = runPlayer {
        store.put("private","false")
        store.put("preload","true")
        val before = withContext(Dispatchers.IO) { WarmCache.bytes(context) }
        oneTimeRedirect(true)
        assertEquals(before,withContext(Dispatchers.IO) { WarmCache.bytes(context) })
    }

    private suspend fun oneTimeRedirect(preload: Boolean) {
        val hits = java.util.concurrent.atomic.AtomicInteger()
        val gate = java.net.ServerSocket(0,2,java.net.InetAddress.getByName("127.0.0.1"))
        val target = uri("master.m3u8")
        val serving = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            while (!gate.isClosed) {
                val conn = try { gate.accept() } catch (_: java.io.IOException) { break }
                conn.use {
                    it.soTimeout = 2500
                    val input = it.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { }
                    val status = if (hits.incrementAndGet() == 1) "302 Found\r\nLocation: $target" else "410 Gone"
                    it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
        }
        try {
            val file = if (preload) "once.mp4" else "once?id=1"
            val link = "http://127.0.0.1:${gate.localPort}/$file"
            val item = Playback(singleFilm("单次链接",link,if (preload) "sample" else "ephemeral:test"))
            assertEquals(preload,WarmCache.eligible(item))
            start(item)
            rendered("HLS untyped redirect",1300)
            assertEquals(androidx.media3.common.MimeTypes.APPLICATION_M3U8,service.current?.manifest?.mime)
            assertTrue(service.quality.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length >= 3 })
            assertEquals(1,hits.get())
        } finally {
            gate.close()
            serving.cancelAndJoin()
        }
    }

    @Test fun hlsSplicesAndClock() = runPlayer {
        val media=movie("long.m3u8","splice")
        start(media)
        rendered("splice-through",5_600)
        assertEquals(40_000L,player.duration)
        assertEquals(2,service.hlsTimeline?.breaks)
        assertEquals(8000L,service.hlsTimeline?.removedMs)
        val stats=withContext(Dispatchers.IO) {
            val url=java.net.URL(media.episode.url.substringBeforeLast('/')+"/stats")
            val connection=url.openConnection().apply { connectTimeout=3000; readTimeout=3000 }
            org.json.JSONObject(connection.getInputStream().bufferedReader().use { it.readText() })
        }
        val requests=stats.getJSONArray("requested")
        val ids=(0 until requests.length()).map { requests.getInt(it) }
        report("splice manifests=${stats.getInt("manifests")} requested=$ids")
        assertEquals(1,stats.getInt("manifests"))
        assertTrue(1 in ids && 3 in ids && 0 !in ids && 2 !in ids)
        player.pause()
        player.seekTo(18_000)
        await("seek clean") { player.playbackState==Player.STATE_READY && player.currentPosition in 17_950..18_050 }
        service.toggleHls(requireNotNull(service.current),false)
        await("restore original") { player.duration==48_000L && player.playbackState==Player.STATE_READY }
        report("splice original=${player.duration} position=${player.currentPosition} paused=${!player.playWhenReady}")
        assertFalse(player.playWhenReady)
        assertTrue(player.currentPosition in 25_900..26_100)
        service.toggleHls(requireNotNull(service.current),true)
        await("back to clean") { player.duration==40_000L && player.playbackState==Player.STATE_READY }
        report("splice restored=${player.duration} position=${player.currentPosition} paused=${!player.playWhenReady}")
        assertFalse(player.playWhenReady)
        assertTrue(player.currentPosition in 17_900..18_100)
        start(movie("long.m3u8","splice").copy(start=17000L,savedDuration=48000L))
        rendered("splice resume",9000)
        assertTrue(player.currentPosition in 9000..13000)
        start(movie("long.m3u8","splice").copy(start=17000L))
        rendered("splice explicit",17000)
        assertTrue(player.currentPosition in 17000..21000)
        start(movie("long.m3u8","splice").copy(subtitle="test.srt"))
        rendered("splice sidecar")
        assertEquals(48000L,player.duration)
        assertNull(service.hlsTimeline)
    }

    @Test fun unmarkedLiveWindowAndVodResume() = runPlayer {
        // A third-party catalog can supply a live HLS feed in a VOD episode.
        // Relative position zero expires first. No inferred live state can
        // leak into the next selection, including an actual VOD resume.
        val channel = movie("long.m3u8","window")
        assertFalse(channel.live)
        start(channel)
        rendered("Unmarked live HLS",5_000)
        assertTrue(service.rollingWindow && player.isCurrentMediaItemLive && player.isCurrentMediaItemDynamic)
        delay(4400)
        assertTrue(player.isPlaying && service.failure.isEmpty())
        start(movie("long.m3u8").copy(start=38_000))
        rendered("VOD seek after live",37_500)
        assertFalse(service.rollingWindow || player.isCurrentMediaItemDynamic)
        assertTrue(player.currentPosition in 37_500..45_000)
        start(movie("long.m3u8","window").copy(start=1_000))
        rendered("Ignore obsolete live progress",5_000)
        assertTrue(player.isCurrentMediaItemLive && player.isCurrentMediaItemDynamic)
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

    /** Physical device only, using the isolated guest package and an explicit
     * ADB reverse for the generated fixture. No account media or device volume changes. */
    @Test fun rejectedQualityKeepsPlaying() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("qualityFaults") == "1")
        check(context.packageName == "cn.liuguang.cinema.inventoryqa.debug")
        runPlayer {
            val catalog = CinemaData.catalog
            val initial = catalog.entries.value
            val origin = uri("cinema.mp4")
            val site = Site(origin,"local-reject","本地测试",1,origin)
            val test = Repository(origin,"本地测试",org.json.JSONObject(),listOf(site),emptyList())
            val rows = initial + test
            val base = StreamChoice("原画",uri("long.m3u8"),1_400_000,720)
            val deny = StreamChoice("超清",uri("cinema.mp4","deny"),2_800_000,1080)
            val broken = StreamChoice("损坏",uri("cinema.mp4","broken"),850_000,480)
            val slow = StreamChoice("延时",uri("cinema.mp4","hold"),700_000,360)
            val good = StreamChoice("低档",uri("v240.m3u8"),400_000,240)
            val movie = Playback(singleFilm("切换回退测试",base.url,site.hash),stream=base.url,
                streams=listOf(base,deny,broken,slow,good),resolvedIndex=0)
            catalog.entries.value = rows
            try {
                start(movie)
                rendered("reject",800)
                await("first frame metadata") { service.feedback.hasPicture }
                check(service.feedback.notice == null)
                val old = requireNotNull(service.current)
                val engine = requireNotNull(service.exo)
                val audio = engine.audioDecoderCounters
                val mark = engine.currentPosition
                service.changeStream(old,deny,automatic=true)
                await("auto rejection",4500) { service.feedback.notice?.failure == true }
                val auto = requireNotNull(service.feedback.notice)
                check(auto.label.startsWith("自动") && service.sourceAutomatic)
                service.feedback.clear(auto)
                service.changeStream(old,deny,automatic=true)
                delay(500)
                check(service.feedback.notice == null)
                service.changeStream(old,slow)
                delay(130)
                service.changeStream(old,deny)
                await("manual rejection",4500) { service.feedback.notice?.failure == true }
                val manual = requireNotNull(service.feedback.notice)
                check(!manual.label.startsWith("自动") && manual.label.contains("保留"))
                check(service.current === old && engine === service.exo && engine.audioDecoderCounters === audio)
                check(engine.currentPosition >= mark + 300 && service.stalls == 0 && service.failure.isBlank())
                report("reject retained=true clock=${engine.currentPosition-mark} sameAudio=true autoThrottled=true manual=true")
                service.feedback.clear(manual)
                service.changeStream(old,broken)
                await("rollback",14000) { service.current !== old && service.current?.stream == base.url &&
                    service.playing && service.feedback.notice?.label?.contains("恢复原画质") == true }
                val restored = requireNotNull(service.current)
                check(engine.currentPosition >= mark - 150 && service.failure.isBlank())
                service.changeStream(restored,good)
                await("manual success",9000) { service.visibleStream == good.url && service.feedback.notice?.failure == false }
                check(!service.sourceAutomatic && service.playing && service.failure.isBlank())
                report("reject rollback=true sameClock=true success=true current=${service.feedback.notice?.label}")
                delay(700)
                check(service.current?.stream == good.url)
            } finally {
                catalog.entries.compareAndSet(rows,initial)
            }
        }
    }

    @Test fun highFrameRate() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("hfr") == "1")
        check(BuildConfig.DEBUG && context.packageName == "cn.liuguang.cinema.qa.debug")
        val mode = args.getString("network","burst")
        check(mode in setOf("normal","burst","scarce"))
        val adaptive = args.getString("abr") == "1"
        val protect = args.getString("guard") != "0"
        val source = if (adaptive) "hfr" else "v1440"
        val session = UUID.randomUUID().toString().take(8)
        val uri = "http://127.0.0.1:41793/$mode/$session/$source.m3u8"
        val capabilities = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.contains("video/avc") }
            .mapNotNull { codec ->
                runCatching {
                    val caps = requireNotNull(codec.getCapabilitiesForType("video/avc").videoCapabilities)
                    val rates = caps.getAchievableFrameRatesFor(2560,1440)
                    val coverage = if (android.os.Build.VERSION.SDK_INT >= 29) {
                        val point = android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint(2560,1440,120)
                        caps.supportedPerformancePoints?.any { it.covers(point) }
                    } else null
                    "${codec.name} supports=${caps.areSizeAndRateSupported(2560,1440,120.0)} measured=${rates?.upper?.toInt() ?: -1} hfrPoint=$coverage"
                }.getOrNull()
            }
        capabilities.forEach { report("hfr decoder $it") }
        runPlayer {
            store.put("weak",protect.toString())
            store.put("routes","auto")
            store.put("buffer","2")
            store.put("adaptive",adaptive.toString())
            val start = SystemClock.elapsedRealtime()
            val title = Playback(singleFilm("流光高帧率测试",uri,"ephemeral:test"))
            activity.model.play(title)
            await("player service",20_000) { PlaybackService.instance.value?.exo != null }
            val exo = requireNotNull(service.exo)
            exo.volume = 0f
            var underruns = 0
            val observer = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                override fun onAudioUnderrun(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                                             bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    underruns++
                }
            }
            exo.addAnalyticsListener(observer)
            try {
                rendered("hfr mode=$mode adaptive=$adaptive",200L,35_000)
                val ready = SystemClock.elapsedRealtime()
                val constraints = exo.trackSelectionParameters
                report("hfr started=${ready-start}ms panel=${activity.window.decorView.display.refreshRate}")
                report("hfr viewport=${constraints.viewportWidth}x${constraints.viewportHeight} max=${constraints.maxVideoWidth}x${constraints.maxVideoHeight} fps=${constraints.maxVideoFrameRate} bitrate=${constraints.maxVideoBitrate}")
                for (group in exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }) {
                    val labels = (0 until group.length).map { i ->
                        val fmt = group.getTrackFormat(i)
                        val support = androidx.media3.exoplayer.video.MediaCodecVideoRenderer.supportsFormat(
                            context,androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT,fmt)
                        "${fmt.height}:${group.getTrackSupport(i)}:${group.isTrackSelected(i)}:${support.toString(16)}"
                    }
                    report("hfr group adaptive=${group.isAdaptiveSupported} entries=$labels")
                }
                val heights = mutableListOf<Int>()
                var lastLog = -5000L
                var minReserve = Long.MAX_VALUE
                var samples = 0
                var high = 0
                var guarded = 0
                while (SystemClock.elapsedRealtime()-ready < 82_000L && exo.currentPosition < 46_500L &&
                       exo.playbackState != Player.STATE_ENDED && service.failure.isEmpty()) {
                    if (service.protecting) guarded++
                    val video = exo.videoDecoderCounters
                    val format = exo.videoFormat
                    val height = format?.height ?: 0
                    if (height > 0 && heights.lastOrNull() != height) heights.add(height)
                    if (exo.isPlaying) {
                        samples++
                        if (height == 1440 && activity.window.decorView.display.refreshRate >= 115f) high++
                        if (exo.currentPosition in 4500..41_000) minReserve = minOf(minReserve,exo.totalBufferedDuration)
                    }
                    if (exo.currentPosition - lastLog >= 5000) {
                        lastLog = exo.currentPosition
                        report("hfr pos=$lastLog h=$height fps=${format?.frameRate} hz=${activity.window.decorView.display.refreshRate} vote=${activity.window.attributes.preferredRefreshRate} modeId=${activity.window.attributes.preferredDisplayModeId} buffer=${exo.totalBufferedDuration} bps=${service.estimate} rendered=${video?.renderedOutputBufferCount} drop=${video?.droppedBufferCount} skip=${video?.skippedOutputBufferCount}")
                    }
                    delay(180)
                }
                val elapsed = SystemClock.elapsedRealtime() - ready
                val counters = exo.videoDecoderCounters
                val frames = counters?.renderedOutputBufferCount ?: 0
                val audio = exo.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                report("hfr summary mode=$mode auto=$adaptive levels=$heights pos=${exo.currentPosition} elapsed=$elapsed reserve=$minReserve high=$high/$samples protection=$protect active=$guarded")
                report("hfr rendered=$frames drop=${counters?.droppedBufferCount} skip=${counters?.skippedOutputBufferCount} audio=$audio stalls=${service.stalls} underruns=$underruns")
                assertTrue("Decoder failed",service.failure.isEmpty())
                assertTrue("Both clocks must advance",audio > 500 && frames > 500 && exo.currentPosition >= 45_000L)
                if (!adaptive) {
                    assertEquals(listOf(1440),heights)
                    assertTrue("Output below 95% of 120 fps",frames >= exo.currentPosition * 114L/1000)
                } else {
                    assertTrue("Never recovered to HD",heights.any { it >= 720 })
                    if (mode == "scarce") {
                        val down = heights.zipWithNext().indexOfFirst { (a,b) -> b < a }
                        assertTrue("No downshift under bandwidth pressure",down >= 0)
                        assertTrue("Did not recover after bandwidth pressure",
                            heights.drop(down+2).any { it > heights[down+1] })
                    }
                }
                if (mode == "normal" || !protect) assertEquals("Fast network changed policy",0,guarded)
                assertEquals("Audio buffer ran dry",0,underruns)
                assertEquals("Playback stalled",0,service.stalls)
            } finally {
                exo.removeAnalyticsListener(observer)
            }
        }
    }

    // Keep stack sampling off the UI thread. Only emit class/method names for
    // synthetic QA media when a UI heartbeat is missing for at least a second.
    private suspend fun diagnoseStall(enabled: Boolean, block: suspend (java.util.concurrent.atomic.AtomicLong) -> Unit) = coroutineScope {
        val heartbeat = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val main = android.os.Looper.getMainLooper().thread
        val watch = if (enabled) launch(Dispatchers.Default) {
            var left = 5
            while (isActive && left > 0) {
                delay(1000)
                val gap = SystemClock.elapsedRealtime() - heartbeat.get()
                if (gap < 1100) continue
                left--
                for ((thread,frames) in Thread.getAllStackTraces()) {
                    if (thread !== main && !thread.name.startsWith("ExoPlayer:Playback")) continue
                    val role = if (thread === main) "UI" else "EXO"
                    val trace = frames.take(8).joinToString(" ") { it.className.substringAfterLast('.') + "." + it.methodName + "/" + it.lineNumber }
                    report("Clock gap=$gap role=$role state=${thread.state} $trace")
                }
            }
        } else null
        try { block(heartbeat) } finally { watch?.cancelAndJoin() }
    }

    @Test fun fixedRenditionContinuity() = runPlayer {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("diagnoseStall") == "1")
        if (args.getString("render") == "texture") store.put("render","texture")
        val failed = mutableListOf<Int>()
        for (height in listOf(240,480,720)) {
            start(movie("v$height.m3u8"))
            rendered("HLS fixed $height",800,30000)
            val active = requireNotNull(service.exo)
            val anchor = active.currentPosition
            val start = SystemClock.elapsedRealtime()
            var longest = 0L
            diagnoseStall(true) { heartbeat ->
                while (SystemClock.elapsedRealtime()-start < 14_000 && service.exo === active &&
                    active.currentPosition - anchor < 11_000 && service.failure.isEmpty()) {
                    delay(250)
                    val now = SystemClock.elapsedRealtime()
                    longest = maxOf(longest,now - heartbeat.getAndSet(now))
                }
            }
            val same = service.exo === active
            val elapsed = SystemClock.elapsedRealtime()-start
            val advanced = if (same) active.currentPosition - anchor else 0
            val frames = if (same) active.videoDecoderCounters?.renderedOutputBufferCount ?: 0 else 0
            val audio = if (same) active.audioDecoderCounters?.renderedOutputBufferCount ?: 0 else 0
            report("Clock fixed=$height surface=${service.videoSurface} same=$same elapsed=$elapsed advanced=$advanced gap=$longest frames=$frames audio=$audio stalls=${service.stalls}")
            if (!same || service.failure.isNotEmpty() || service.stalls != 0 || advanced < 10_500 ||
                elapsed - advanced > 1000 || frames < 230 || audio < 448) failed += height
        }
        assertTrue("Discontinuous fixed renditions $failed", failed.isEmpty())
    }

    @Test fun adaptiveWeakNetwork() = runPlayer {
        store.put("weak","true")
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("mode","shape")
        if (args.getString("render") == "texture") store.put("render","texture")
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
        diagnoseStall(args.getString("diagnoseStall") == "1") { heartbeat ->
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
                heartbeat.set(SystemClock.elapsedRealtime())
                delay(250)
            }
        }
        report("ABR summary $variants position=${player.currentPosition} stalls=${service.stalls} audio=${service.exo?.audioDecoderCounters?.renderedOutputBufferCount} error=${service.failure}")
        assertTrue(service.failure.isEmpty())
        assertTrue("Insufficient playback",player.currentPosition>53000)
        assertTrue("Insufficient rendered frames across decoders", completed + rendered > 1200)
        if (mode == "shape") {
            assertTrue("No rendition transition", variants.distinct().size>=2)
            assertEquals("The shaped link can carry the baseline continuously",0,service.stalls)
        }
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

    @Test fun preserveScenesAndContinueManualOrder() = runPlayer {
        val film = Film("test-series","scene-test","保留片段测试",lines=listOf(Line("测试",
            listOf(3,1,2).map { Episode("第${it}集",uri("cinema.mp4")) })))
        val index = film.lines.single().episodeIndex
        val timing = EpisodeTiming(intro=12500,tail=9500,own=true,
            keepOpening=true,opening=3100,keepEnding=true,ending=3000)
        try {
            timing.save(store,film)
            store.episodeOrders.save(film,0,index.encode(listOf(2,0)))
            store.flush()
            val restored=withContext(Dispatchers.IO) { Vault(context).episodeOrders.get(film,0) }
            assertEquals(listOf(2,0,1),restored.indices)
            start(Playback(film,index=2))
            rendered("Opening before credits",450)
            assertTrue("opening retained",player.currentPosition<3100)
            rendered("Skipped only the marked intro",12800,9500)
            val duration=player.duration
            assertTrue(duration>24000)
            player.seekTo(duration-9300)
            await("Post-credits scene") { player.isPlaying && player.currentPosition>=duration-3100 }
            assertEquals(2,service.current!!.index)
            player.seekTo(duration-8750)
            delay(1250)
            assertTrue("manual replay must not trigger twice",player.currentPosition<duration-5000)
            assertTrue(service.advance(1))
            await("Pinned episode not physical index") { service.current?.index==0 && service.playing }
            rendered("Second opening",300)
            assertTrue(player.currentPosition<3100)
            report("Opening, ending, manual replay and durable reordered playback passed")
        } finally {
            store.episodeOrders.save(film,0,null)
            EpisodeTiming().save(store,film)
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
        val options=PlaybackOptions(preload=true,weakNetwork=false)
        suspend fun usage()=withContext(Dispatchers.IO) { WarmCache.bytes(context) }
        val before=usage()
        assertFalse(WarmCache.preload(context,sample,options.copy(weakNetwork=true),limit))
        assertFalse(WarmCache.preload(context,sample.copy(headers=mapOf("Origin" to "https://example.org")),options,limit))
        assertFalse(WarmCache.preload(context,sample,options,8L*1024*1024+1))
        assertEquals(before,usage())
        assertTrue(WarmCache.preload(context,sample,options.copy(weakNetwork=true),limit,reserveChecked=true))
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
