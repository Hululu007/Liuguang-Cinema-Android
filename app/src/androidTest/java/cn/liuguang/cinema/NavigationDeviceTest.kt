package cn.liuguang.cinema

import android.graphics.Rect
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.BackEventCompat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.content.Intent
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt in on a clean guest test installation. Uses the real vsync clock, not the Compose test clock. */
class NavigationDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private fun report(text: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })
    private var localHost: MainActivity? = null

    // UiAutomation subscribes to window events. Keep the accessibility run as
    // the default, and compare it with a separate process locating identical
    // click targets before timing without registering an accessibility service.
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun localEntry(host: MainActivity, labels: Array<out String>, dock: Boolean): Rect {
        fun root(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) root(view.getChildAt(i))?.let { return it }
            return null
        }
        fun find(node: SemanticsNode): Rect? {
            val config = node.config
            val matches = (config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()).any { text ->
                labels.any { if (dock) text == it else it in text }
            }
            if (matches && (dock || SemanticsActions.OnClick in config)) {
                val b = node.boundsInWindow
                if (!b.isEmpty && (!dock || b.center.y > host.window.decorView.height*.74f)) {
                    val at = IntArray(2)
                    host.window.decorView.getLocationOnScreen(at)
                    return Rect(b.left.toInt(),b.top.toInt(),b.right.toInt(),b.bottom.toInt()).apply { offset(at[0],at[1]) }
                }
            }
            return node.children.firstNotNullOfOrNull(::find)
        }
        val limit = SystemClock.elapsedRealtime() + 2300
        do {
            var result: Rect? = null
            runner.runOnMainSync { result = root(host.window.decorView)?.semanticsOwner?.rootSemanticsNode?.let(::find) }
            result?.let { return it }
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < limit)
        error("No local entry: ${labels.first()}")
    }

    private fun entry(vararg labels: String, dock: Boolean = false): Rect {
        localHost?.let { return localEntry(it,labels,dock) }
        val bounds = Rect()
        val ui = runner.uiAutomation
        fun find(node: AccessibilityNodeInfo): Boolean {
            if (node.packageName != app.packageName) return false
            if (node.isVisibleToUser && labels.any {
                    if (dock) node.text?.toString() == it || node.contentDescription?.toString() == it
                    else node.text?.contains(it) == true || node.contentDescription?.contains(it) == true
                }) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && target.packageName == app.packageName && target.isVisibleToUser) {
                    if (dock || target.isClickable) {
                        target.getBoundsInScreen(bounds)
                        if (!bounds.isEmpty && (!dock || bounds.centerY() > app.resources.displayMetrics.heightPixels*.74f)) return true
                    }
                    target = target.parent
                }
            }
            for (i in 0 until node.childCount) if (node.getChild(i)?.let(::find) == true) return true
            return false
        }
        val deadline = SystemClock.elapsedRealtime() + 2300
        do {
            val root = ui.rootInActiveWindow
            if (root != null && find(root)) return bounds
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No visible entry: ${labels.first()}")
    }

    private var lastLift = 0L
    private fun tap(host: MainActivity, point: Rect) {
        val origin = IntArray(2)
        runner.runOnMainSync { host.window.decorView.getLocationOnScreen(origin) }
        val start = SystemClock.uptimeMillis()
        val x = point.exactCenterX()-origin[0]
        val y = point.exactCenterY()-origin[1]
        sendTouch(host,start,MotionEvent.ACTION_DOWN,x,y)
        SystemClock.sleep(62)
        lastLift = System.nanoTime()
        sendTouch(host,start,MotionEvent.ACTION_UP,x,y)
    }
    private fun sendTouch(host: MainActivity,start: Long,action: Int,x: Float,y: Float) {
        runner.runOnMainSync {
            val view = host.window.decorView
            check(host.hasWindowFocus() && x in 0f..view.width.toFloat() && y in 0f..view.height.toFloat())
            val touch = MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,x,y,0)
            touch.source = InputDevice.SOURCE_TOUCHSCREEN
            try { host.dispatchTouchEvent(touch) } finally { touch.recycle() }
        }
    }
    private fun swipe(host: MainActivity,right: Boolean) {
        val view = host.window.decorView
        val start = SystemClock.uptimeMillis()
        val y = view.height*.60f
        for (i in 0..18) {
            val x = view.width * (.15f + .70f * (if (right) i else 18-i)/18f)
            val type = when (i) { 0 -> MotionEvent.ACTION_DOWN; 18 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            sendTouch(host,start,type,x,y)
            if (i < 18) SystemClock.sleep(10)
        }
    }
    private fun dragDock(host: MainActivity,from: Screen,to: Screen,cancel: Boolean=false) {
        val a = entry(from.title,dock=true)
        val b = entry(to.title,dock=true)
        report("dock=$from-$to from=${a.centerX()},${a.centerY()} to=${b.centerX()},${b.centerY()} cancel=$cancel")
        val origin = IntArray(2)
        runner.runOnMainSync { host.window.decorView.getLocationOnScreen(origin) }
        val start = SystemClock.uptimeMillis()
        val y = a.exactCenterY()-origin[1]
        for (i in 0..24) {
            val x = a.exactCenterX()+(b.exactCenterX()-a.exactCenterX())*i/24f-origin[0]
            val type = when (i) {
                0 -> MotionEvent.ACTION_DOWN
                24 -> if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            sendTouch(host,start,type,x,y)
            if (i < 24) SystemClock.sleep(11)
        }
    }
    private fun predictive(host: MainActivity,commit: Boolean) {
        val dispatcher = host.onBackPressedDispatcher
        fun event(fraction: Float) = BackEventCompat(fraction*240f,520f,fraction,BackEventCompat.EDGE_LEFT)
        runner.runOnMainSync { dispatcher.dispatchOnBackStarted(event(0f)) }
        for (n in 1..14) {
            SystemClock.sleep(12)
            runner.runOnMainSync { dispatcher.dispatchOnBackProgressed(event(n/20f)) }
        }
        runner.runOnMainSync { if (commit) dispatcher.onBackPressed() else dispatcher.dispatchOnBackCancelled() }
    }

    @Test fun forwardBackAndTabs() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("motionQA") == "1")
        val guestInventory = app.packageName == "cn.liuguang.cinema.inventoryqa.debug"
        check(BuildConfig.BUILD_TYPE == "debug" && app.packageName == BuildConfig.APPLICATION_ID &&
            (guestInventory || app.packageName == "cn.liuguang.cinema.qa.debug"))
        report("debuggable=${app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0}")
        report("foreground-request")
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        run {
            var resumed: MainActivity? = null
            val deadline = SystemClock.elapsedRealtime()+25_000L
            while (resumed == null && SystemClock.elapsedRealtime() < deadline) {
                runner.runOnMainSync {
                    resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull { it.model.ready && it.hasWindowFocus() }
                }
                if (resumed == null) SystemClock.sleep(100)
            }
            val host = requireNotNull(resumed)
            val model = host.model
            if (guestInventory) check(model.catalog.entries.value.isEmpty() &&
                cn.liuguang.cinema.data.Account.read(model.store).isEmpty() &&
                !model.store.flag("link.enabled") && model.store.string("bili.session").isBlank())
            if (InstrumentationRegistry.getArguments().getString("localTargets") == "1") localHost = host
            report("localTargets=${localHost != null}")
            check(!model.reduced && android.animation.ValueAnimator.areAnimatorsEnabled())
            report("foreground-ready")
            report("sharedProtocol=${cn.liuguang.cinema.ui.ScannerMotion.protocol}")
            val frames = ConcurrentLinkedQueue<FrameMetrics>()
            val handler = HandlerThread("qa-motion").apply { start() }
            val lostReports = java.util.concurrent.atomic.AtomicInteger()
            val listener = Window.OnFrameMetricsAvailableListener { _, info, lost ->
                lostReports.addAndGet(lost)
                frames.add(FrameMetrics(info))
            }
            fun go(screen: Screen) { runner.runOnMainSync { model.go(screen) } }
            fun back() { runner.runOnMainSync { model.back() } }
            fun requirePage(page: Screen) {
                var correct = false
                runner.runOnMainSync { correct = model.screen == page && host.hasWindowFocus() }
                check(correct) { "Unsettled route for $page, current=${model.screen}" }
            }
            // Diagnostic only. Stack inspection incurs overhead. Do not enable when
            // comparing timings. Record method names and counts, never arguments.
            val sample = InstrumentationRegistry.getArguments().getString("sample") == "1"
            if (InstrumentationRegistry.getArguments().getString("staticGlass") == "1") {
                runner.runOnMainSync { model.optics = "rest" }
            }
            fun measure(key: String, target: Screen, act: () -> Unit) {
                frames.clear()
                lostReports.set(0)
                val stacks = mutableListOf<List<String>>()
                val thread = if (sample && key in listOf("menu","tab-left","menu-warm","open-Cloud","back")) {
                    val ui = android.os.Looper.getMainLooper().thread
                    kotlin.concurrent.thread(name="qa-stack") {
                        val limit = SystemClock.uptimeMillis()+460L
                        while (SystemClock.uptimeMillis() < limit) {
                            val trace = ui.stackTrace
                            if (trace.none { it.methodName == "nativePollOnce" }) {
                                stacks += trace.map { it.className.substringAfterLast('.') + "." + it.methodName }
                            }
                            SystemClock.sleep(5)
                        }
                    }
                } else null
                val start = System.nanoTime()
                lastLift = 0L
                act()
                val release = if (lastLift > start && key != "sequence") lastLift else start
                SystemClock.sleep(if (key in listOf("menu","first-tab")) 1100 else 660)
                thread?.join()
                if (stacks.isNotEmpty()) {
                    fun frequent(methods: List<String>) = methods.groupingBy { it }.eachCount()
                        .entries.sortedByDescending { it.value }.take(9).joinToString(" ") { "${it.value}*${it.key.take(60)}" }
                    report("stacks=$key count=${stacks.size} top=${frequent(stacks.mapNotNull { it.firstOrNull() })}")
                    report("hot=$key ${frequent(stacks.flatMap { it.take(20).distinct() })}")
                }
                requirePage(target)
                val collected = frames.filter { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) >= start }
                    .distinctBy { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
                val first = collected.firstOrNull()?.let { (it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)-start)/1000 }
                val done = collected.firstOrNull()?.let { it.getMetric(FrameMetrics.TOTAL_DURATION)/1000 + (first ?: 0) }
                val work = collected.map { it.getMetric(FrameMetrics.TOTAL_DURATION)/1000 }.sorted()
                val intervals = collected.map { it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) }
                    .zipWithNext { a,b -> (b-a)/1000 }.filter { it > 0 }.sorted()
                val layout = collected.maxOfOrNull { it.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)/1000 }
                val draw = collected.maxOfOrNull { it.getMetric(FrameMetrics.DRAW_DURATION)/1000 }
                val missed = if (Build.VERSION.SDK_INT >= 31) collected.count {
                    val limit = it.getMetric(FrameMetrics.DEADLINE)
                    limit > 0 && it.getMetric(FrameMetrics.TOTAL_DURATION) > limit
                } else -1
                fun List<Long>.pct(n: Int) = if (isEmpty()) 0L else this[lastIndex*n/100]
                // Count gaps during the active part only. Long stationary holds and
                // starting a second gesture are not missed vsyncs of the first motion.
                val active = collected.filter {
                    it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) - release in 0L..225_000_000L
                }
                if (InstrumentationRegistry.getArguments().getString("timing") == "1") {
                    fun us(m: FrameMetrics, metric: Int) = m.getMetric(metric)/1000
                    val detail = active.take(10).joinToString(" ") {
                        val at = (it.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) - release)/1000
                        "$at/${us(it,FrameMetrics.ANIMATION_DURATION)}/${us(it,FrameMetrics.LAYOUT_MEASURE_DURATION)}/${us(it,FrameMetrics.DRAW_DURATION)}"
                    }
                    report("timing=$key us=$detail")
                }
                val gaps = active.zipWithNext { a,b ->
                    (b.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)-a.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP))/1000
                }
                val gpu = if (Build.VERSION.SDK_INT >= 31) active.maxOfOrNull { it.getMetric(FrameMetrics.GPU_DURATION)/1000 } else null
                val anim = active.maxOfOrNull { it.getMetric(FrameMetrics.ANIMATION_DURATION)/1000 }
                val cpu = active.maxOfOrNull { f -> (f.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) +
                    f.getMetric(FrameMetrics.ANIMATION_DURATION) + f.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) +
                    f.getMetric(FrameMetrics.DRAW_DURATION))/1000 }
                report("active=$key ticks=${active.size} maxGapUs=${gaps.maxOrNull()} over12ms=${gaps.count { it > 12500 }} over20ms=${gaps.count { it > 20833 }} cpu=$cpu anim=$anim gpu=$gpu lostReports=${lostReports.get()}")
                report("motion=$key count=${work.size} firstUs=$first doneUs=$done intervalUs=${intervals.pct(50)} p50=${work.pct(50)} p90=${work.pct(90)} max=${work.pct(100)} layout=$layout draw=$draw late=$missed")
                check(work.size >= 3) { "No visible motion at $key" }
            }
            runner.runOnMainSync {
                host.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                host.window.addOnFrameMetricsAvailableListener(listener,Handler(handler.looper))
                model.go(Screen.Home)
            }
            try {
                SystemClock.sleep(900)
                val display = host.window.decorView.display
                report("hz=${display?.refreshRate} adaptive=${Build.VERSION.SDK_INT>=36 && display?.hasArrSupport()==true}")
                measure("first-tab",Screen.Mine) { go(Screen.Mine) }
                SystemClock.sleep(600)
                val coldMenu = entry(Screen.Settings.title)
                report("coldMenu=${coldMenu.centerX()},${coldMenu.centerY()}")
                measure("menu",Screen.Settings) { tap(host,coldMenu) }
                measure("menu-back",Screen.Mine,::back)
                measure("tab-left",Screen.Home) { go(Screen.Home) }
                measure("tab-right",Screen.Mine) { go(Screen.Mine) }
                measure("forward",Screen.Settings) { go(Screen.Settings) }
                measure("back",Screen.Mine,::back)
                val warmMenu = entry(Screen.Settings.title)
                measure("menu-warm",Screen.Settings) { tap(host,warmMenu) }
                measure("menu-warm-back",Screen.Mine,::back)
                if (InstrumentationRegistry.getArguments().getString("shortMotion") == "1") return
                go(Screen.Settings)
                SystemClock.sleep(110)
                back()
                SystemClock.sleep(70)
                go(Screen.Home)
                SystemClock.sleep(50)
                go(Screen.Mine)
                SystemClock.sleep(550)
                requirePage(Screen.Mine)
                tap(host,entry(Screen.Settings.title))
                SystemClock.sleep(500)
                requirePage(Screen.Settings)
                report("rapid=ok")
                measure("cancel",Screen.Settings) { predictive(host,false) }
                measure("commit",Screen.Mine) { predictive(host,true) }
                measure("drag-right",Screen.Library) { swipe(host,true) }
                measure("drag-left",Screen.Mine) { swipe(host,false) }
                measure("dock-cancel",Screen.Mine) { dragDock(host,Screen.Mine,Screen.Library,cancel=true) }
                measure("dock-start",Screen.Home) { dragDock(host,Screen.Mine,Screen.Home) }
                measure("dock-end",Screen.Mine) { dragDock(host,Screen.Home,Screen.Mine) }
                // The rapid left/right pattern from the 30 fps recording. Press actual
                // targets, including a second tap before the first transition has settled.
                val targets = Screen.primary.associateWith { entry(it.title,dock=true) }
                val sequence = listOf(1,0,4,1,3,2,4,0,2,1,4)
                measure("sequence",Screen.Mine) {
                    sequence.forEachIndexed { index,next ->
                        tap(host,targets.getValue(Screen.primary[next]))
                        SystemClock.sleep(if (index%3 == 0) 58L else 133L)
                    }
                }
                runner.runOnMainSync { model.libraryTab = 3 }
                for ((page, label) in listOf(Screen.History to "历史",Screen.Favorites to "收藏")) {
                    val tile = entry(page.title,label)
                    report("tile=${page.name} center=${tile.centerX()},${tile.centerY()} size=${tile.width()}x${tile.height()}")
                    measure("shortcut-${page.name}",page) { tap(host,tile) }
                    runner.runOnMainSync {
                        check(model.stack.toList() == listOf(Screen.Mine,page) && model.libraryTab == 3)
                    }
                    measure("return-${page.name}",Screen.Mine,::back)
                }
                for (page in listOf(Screen.PlayerSettings,Screen.Caption,Screen.Downloads,Screen.Widgets,Screen.Cloud)) {
                    measure("open-${page.name}",page) { go(page) }
                    measure("close-${page.name}",Screen.Mine,::back)
                }
                runner.runOnMainSync {
                    model.libraryTab = 0
                    model.go(Screen.Cloud)
                    model.go(Screen.Local)
                    check(model.back() && model.screen == Screen.Cloud)
                    check(model.back() && model.screen == Screen.Mine)
                }
                report("origins=ok")
            } finally {
                runner.runOnMainSync {
                    host.window.removeOnFrameMetricsAvailableListener(listener)
                    host.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                handler.quitSafely()
                handler.join(2000)
                localHost = null
            }
        }
    }
}
