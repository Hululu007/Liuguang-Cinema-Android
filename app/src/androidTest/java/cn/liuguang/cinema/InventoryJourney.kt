package cn.liuguang.cinema

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.data.Account
import cn.liuguang.cinema.data.groupSearch
import cn.liuguang.cinema.player.PlaybackService

/**
 * Opt-in real input check. Only the dedicated inventory package may receive the
 * temporary sources. Never serialize a node, input field, origin, title or player URL.
 * The operator handles variant catalog layouts, seek and track controls on the phone.
 */
internal class InventoryJourney {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var host: MainActivity
    private val model get() = host.model
    private fun report(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    private val hazards = listOf("爬虫加载中","组件读取失败","站点没有返回可播放地址","站点未返回可播放地址","站点未返回可播放适配")
    private val warnings = hashSetOf<Int>()
    private fun inspect(text: String) {
        hazards.forEachIndexed { i,hint -> if (text.contains(hint)) warnings.add(i) }
    }

    private fun waitFor(ms: Long, test: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime()+ms
        do {
            if (test()) return true
            SystemClock.sleep(170)
        } while (SystemClock.elapsedRealtime() < end)
        return false
    }
    private fun onUi(test: () -> Boolean): Boolean {
        var result=false
        runner.runOnMainSync { result=test() }
        return result
    }

    private fun find(node: AccessibilityNodeInfo, match: (AccessibilityNodeInfo,String) -> Boolean): AccessibilityNodeInfo? {
        if (node.packageName != app.packageName) return null
        val label = listOfNotNull(node.text,node.contentDescription).joinToString("\n").trim()
        if (node.isVisibleToUser) {
            inspect(label)
            if (node.isEnabled && match(node,label)) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            find(child,match)?.let { return it }
        }
        return null
    }
    private fun screen(match: (AccessibilityNodeInfo,String) -> Boolean) =
        runner.uiAutomation.rootInActiveWindow?.let { find(it,match) }

    private fun tap(label: String, ms: Long = 6500L, prefix: Boolean = false, hit:Boolean=false): Boolean {
        var target: Rect? = null
        if (!waitFor(ms) {
                val node = screen { target,text ->
                    (!hit || !target.isEditable && Rect().also { target.getBoundsInScreen(it) }.centerY()>app.resources.displayMetrics.heightPixels/6) &&
                        text.lines().any { if (prefix) it.trim().startsWith(label) else it.trim()==label }
                } ?: return@waitFor false
                target=Rect().also { node.getBoundsInScreen(it) }
                target?.isEmpty == false
            }) return false
        val bounds=target ?: return false
        if (runner.uiAutomation.rootInActiveWindow?.packageName!=app.packageName) return false
        val at=SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
            val ev=MotionEvent.obtain(at,SystemClock.uptimeMillis(),action,bounds.exactCenterX(),bounds.exactCenterY(),0)
            ev.source=InputDevice.SOURCE_TOUCHSCREEN
            try { check(runner.uiAutomation.injectInputEvent(ev,true)) } finally { ev.recycle() }
            if (action==MotionEvent.ACTION_DOWN) SystemClock.sleep(60)
        }
        SystemClock.sleep(390)
        return true
    }
    private fun type(value: String): Boolean {
        val changed = waitFor(6000) {
            val node=screen { n,_ -> n.isEditable } ?: return@waitFor false
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)
            })
        }
        SystemClock.sleep(430)
        return changed
    }

    private fun launch() {
        check(BuildConfig.DEBUG && app.packageName=="cn.liuguang.cinema.inventoryqa.debug" &&
            args.getString("physicalQa")=="1")
        report("foreground-request")
        app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        check(waitFor(25000) { onUi {
            val ready = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().firstOrNull { it.model.ready && it.hasWindowFocus() }
                ?: return@onUi false
            host=ready
            true
        } })
        check(onUi { Account.read(model.store).isEmpty() && model.store.string("bili.session").isBlank() &&
            !model.store.flag("link.enabled") })
        report("foreground-ready")
        SystemClock.sleep(900)
    }
    private fun guided(origins: List<String>?) {
        fun step(name: String, passed: Boolean): Boolean {
            report("gesture=$name done=$passed")
            return passed
        }
        if (origins!=null) {
            check(onUi { model.catalog.entries.value.isEmpty() })
            if (!step("import",tap("导入片源"))) return
            if (!step("inputs",type(origins.joinToString("\n")))) return
            if (!step("batch",tap("批量导入"))) return
            if (!step("confirm",tap("确认导入"))) return
            if (!step("enabled",waitFor(75000) { onUi { model.catalog.entries.value.size >= origins.size &&
                    model.selected?.let(model.catalog::authorized)==true && model.screen==Screen.Home } })) return
            SystemClock.sleep(1100)
        }
        if (args.getString("observe")=="1") return
        if (!step("search",tap("搜索"))) return
        if (!step("scope",tap("范围",2400) || tap("2 站",1800))) return
        if (!step("filter",type("师兄"))) return
        // The modal changes height when filtered. Reacquire bounds after it settles.
        fun count(n: Int) = screen { _,label -> label.contains("已选 $n /") }!=null
        if (!step("clear",tap("清空") && waitFor(2500) { count(0) })) return
        if (!step("sites",tap("全选本组",prefix=true) && waitFor(2500) { count(1) } &&
                tap("全选本组",prefix=true) && waitFor(2500) { count(2) })) return
        if (!step("apply",tap("应用范围") && waitFor(2500) { onUi { model.searchSubset.size==2 } })) return
        if (!step("query",type("三体") && tap("搜索"))) return
        if (!step("results",waitFor(55000) { onUi { model.search.results.isNotEmpty() && !model.search.loading } })) return
        val groups = SearchFilter().groups(model.search.results,model.search.keyword)
        val match = groups.firstOrNull() ?: return
        report("hits=${model.search.results.size} groups=${groups.size} sources=${match.choices.size}")
        if (!step("open",tap(match.film.name,hit=true))) return
        step("detail",waitFor(40000) { onUi {
            model.screen==Screen.Detail && model.detail?.film?.lines?.isNotEmpty()==true && model.detail?.loading==false
        } })
    }

    /** Stop by navigating to Mine. Only the app player is muted, never the system. */
    private fun observe() {
        var last=""
        var sequence=0
        var previous: String?=null
        val duration=args.getString("watchMs")?.toLongOrNull()?.coerceIn(10000L,1800000L) ?: 600000L
        val finished=waitFor(duration) {
            var snapshot=""
            val stop=onUi {
                val detail=model.detail
                val service=PlaybackService.instance.value
                val play=service?.current
                val exo=service?.exo
                val key=play?.historyKey
                if (key!=null && previous!=key) sequence++
                previous=key
                if (play!=null && service.player.volume>0f) service.player.volume=0f
                val pos=if (play==null) -1L else service.player.currentPosition
                val durationMs=if (play==null) -1L else service.player.duration
                val vf=exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                val af=exo?.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                val chosen=play?.film ?: detail?.film
                val selected=play?.line ?: detail?.line ?: -1
                val line=chosen?.lines?.getOrNull(selected)
                val order=if (line==null) null else model.store.episodeOrders.get(chosen,selected)
                val details="lines=${chosen?.lines?.size ?: 0} ep=${line?.episodes?.size ?: 0} src=${detail?.alternatives?.size ?: 0} " +
                    "line=$selected idx=${play?.index ?: detail?.index ?: -1} order=${order?.enabled==true} pins=${order?.pinned?.size ?: 0}"
                inspect(model.message)
                inspect(detail?.error.orEmpty())
                inspect(model.page.problem)
                inspect(service?.failure.orEmpty())
                snapshot="page=${model.screen} repos=${model.catalog.entries.value.size} hits=${model.search.results.size} $details " +
                    "n=$sequence q=${play?.streams?.size ?: 0} h=${exo?.videoFormat?.height ?: 0} " +
                    "pos=$pos dur=$durationMs vf=$vf af=$af fail=${!service?.failure.isNullOrBlank()} warnings=${warnings.size}"
                model.screen==Screen.Mine
            }
            if (last!=snapshot) { report(snapshot);last=snapshot }
            if (!stop) SystemClock.sleep(if (snapshot.contains("page=Player")) 1250 else 390)
            stop
        }
        report("operatorFinished=$finished sessions=$sequence warnings=${warnings.size}")
        check(finished && warnings.isEmpty())
    }
    fun run(origins: List<String>?) {
        launch()
        guided(origins)
        observe()
    }
}
