@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.emoji2.text.EmojiCompat
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.platform.LegalAccess
import cn.liuguang.cinema.platform.Reading
import cn.liuguang.cinema.widget.CinemaWidgets
import cn.liuguang.cinema.widget.WidgetSnapshot
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercise the bundled documents through real controls. No preference injection.
 * Only manually selected debug QA profiles may run this test. */
class ReadingDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private fun report(value: String) =
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $value\n") })

    private fun visible(name: String, countdown: Boolean): AccessibilityNodeInfo? {
        val root = runner.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName != app.packageName) return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        var left = 300
        while (pending.isNotEmpty() && --left > 0) {
            val item = pending.removeFirst()
            if (item.packageName != app.packageName) continue
            val text = item.text?.toString().orEmpty()
            if (item.isVisibleToUser && (if (countdown) text.startsWith("$name (") else text == name)) return item
            repeat(minOf(item.childCount,60)) { item.getChild(it)?.let(pending::addLast) }
        }
        return null
    }

    private fun waitFor(name: String, countdown: Boolean = false): AccessibilityNodeInfo {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 15_000) {
            visible(name,countdown)?.let { return it }
            SystemClock.sleep(70)
        }
        error("UI state missing: $name")
    }

    /** On a compact screen the offline controls extend below the viewport.
     * Restrict a real accessibility scroll to the list in our own window. */
    private fun showOfflineAction(label: String) {
        waitFor("打开本地文件")
        // Immediately after closing another list Compose can still expose its
        // outgoing accessibility node until the next frame. Reacquire the list.
        repeat(6) {
            if (visible(label,false) != null) return
            SystemClock.sleep(220)
            if (visible(label,false) != null) return
            check(LegalAccess.stage(app) == Reading.Offline)
            val anchor = listOf("打开本地文件","查看已下载媒体","协议与功能","播放传入的文件")
                .firstNotNullOfOrNull { visible(it,false) } ?: return@repeat
            val list = generateSequence(anchor) { it.parent }.take(8)
                .firstOrNull { it.packageName == app.packageName && it.isVisibleToUser && it.isScrollable }
                ?: return@repeat
            val forward = list.actionList.firstOrNull {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            } ?: AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
            if (!list.performAction(forward.id)) {
                // A real touch gesture also covers devices whose accessibility
                // service reports a scrollable list without implementing the action.
                val rect = android.graphics.Rect()
                list.getBoundsInScreen(rect)
                val root = runner.uiAutomation.rootInActiveWindow ?: return@repeat
                if (rect.width() < 20 || rect.height() < 80 || root.packageName != app.packageName ||
                    root.windowId != list.windowId) return@repeat
                val down = SystemClock.uptimeMillis()
                repeat(12) { step ->
                    val event = android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),
                        when(step) { 0 -> android.view.MotionEvent.ACTION_DOWN
                            11 -> android.view.MotionEvent.ACTION_UP
                            else -> android.view.MotionEvent.ACTION_MOVE },
                        rect.centerX().toFloat(),rect.top + rect.height() * (.82f-.055f*step),0)
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    try { check(runner.uiAutomation.injectInputEvent(event,true)) } finally { event.recycle() }
                    SystemClock.sleep(25)
                }
            }
            SystemClock.sleep(450)
        }
        waitFor(label)
    }

    private fun control(child: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var item = child
        repeat(4) {
            if (item.isClickable || item.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }) return item
            item = item.parent ?: return item
        }
        return item
    }

    private fun click(label: String) {
        val node = control(waitFor(label))
        check(node.packageName == app.packageName && node.isEnabled && node.isVisibleToUser)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "QA control failed: $label" }
    }

    private fun cooled(label: String, page: Reading) {
        val initial = waitFor(label,true)
        val start = SystemClock.elapsedRealtime()
        val disabled = control(initial)
        check(!disabled.isEnabled && !LegalAccess.allowed(app)) { "Enabled during countdown" }
        SystemClock.sleep(1500)
        check(visible(label,false) == null && !LegalAccess.allowed(app))
        val final = control(waitFor(label))
        val elapsed = SystemClock.elapsedRealtime() - start
        check(final.isEnabled && elapsed >= 3_700) { "Visible interval shorter than expected" }
        check(!DirectoryForeground.available() && !CinemaData.ready && !EmojiCompat.isConfigured())
        report("reading page=$page disabled=true thenEnabled=true firstObservedToReadyMs=$elapsed")
    }

    private fun stage(expected: Reading) {
        val timeout = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < timeout) {
            if (LegalAccess.stage(app) == expected) return
            SystemClock.sleep(80)
        }
        error("Expected $expected")
    }

    private fun finishNotice() {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (LegalAccess.stage(app) != Reading.Notice) return
            SystemClock.sleep(80)
        }
        error("Notice acknowledgement did not persist")
    }

    private fun checkOfflineWidgets() {
        check(!LegalAccess.allowed(app))
        val snapshot = CinemaWidgets.continueSnapshot(app)
        check(!snapshot.hasHistory && !CinemaWidgets.hubSnapshot(app).connected)
        runner.runOnMainSync {
            val prior = WidgetSnapshot.emptyContinue().copy(title="测试",episode="样片",statusText="正在播放",
                hasHistory=true,percent=50)
            val root = CinemaWidgets.continueViews(app,0,prior).apply(app,android.widget.FrameLayout(app))
            check(root.findViewById<android.widget.TextView>(R.id.widgetContinueTitle).text.isNotEmpty())
            CinemaWidgets.continueViews(app,0,snapshot).reapply(app,root)
            for (id in intArrayOf(R.id.widgetContinueTitle,R.id.widgetContinueEpisode,
                R.id.widgetContinueStatus,R.id.widgetContinuePercent)) {
                check(root.findViewById<android.widget.TextView>(id).text.isEmpty())
            }
            check(root.findViewById<android.widget.ProgressBar>(R.id.widgetContinueProgress).progress == 0)
        }
        check(!CinemaData.ready && !DirectoryForeground.available() && !EmojiCompat.isConfigured())
        report("reading offlineWidgetReapplyCleared=true")
    }

    private fun cancelOfflineLaunch() {
        // Deliberately absent, private fixture. No file lookup or grant is needed
        // to exercise cancellation. The provider must not be opened on restore.
        val uri = androidx.core.content.FileProvider.getUriForFile(app,app.packageName+".covers",
            java.io.File(app.cacheDir,"shared-art/reading-cancelled.mp4"))
        app.startActivity(Intent(Intent.ACTION_VIEW).setClass(app,MainActivity::class.java)
            .setDataAndType(uri,"video/mp4").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        click("播放传入的文件")
        waitFor("确认文件来源")
        click("取消")
        waitFor("播放传入的文件")
        check(!CinemaData.ready && !DirectoryForeground.available() && !LegalAccess.allowed(app))
    }

    /** The driver pushes its generated clip into this debug app's private cache.
     * Never enumerate a user's media or ask for storage permission. */
    @Test fun offlinePlayback() {
        assumeTrue(args.getString("verifyOfflineMedia") == "1")
        check(BuildConfig.DEBUG && app.packageName in setOf("cn.liuguang.cinema.sitelinkqa.debug","cn.liuguang.cinema.transportqa.debug") ||
            BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug" &&
                android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        check(LegalAccess.stage(app) == Reading.Offline && !CinemaData.ready && !EmojiCompat.isConfigured())
        val sample = java.io.File(app.cacheDir,"shared-art/qa-offline.mp4")
        check(sample.isFile && sample.length() in 524288L..33554432L)
        val uri = androidx.core.content.FileProvider.getUriForFile(app,app.packageName+".covers",sample)
        fun find(view: android.view.View): androidx.media3.exoplayer.ExoPlayer? {
            if (view is androidx.media3.ui.PlayerView) return view.player as? androidx.media3.exoplayer.ExoPlayer
            if (view is android.view.ViewGroup) repeat(view.childCount) {
                find(view.getChildAt(it))?.let { result -> return result }
            }
            return null
        }
        fun currentPlayer(): androidx.media3.exoplayer.ExoPlayer? {
            val current = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filterIsInstance<MainActivity>().singleOrNull() ?: return null
            return find(current.window.decorView)
        }
        val intent = Intent(Intent.ACTION_VIEW).setClass(app,MainActivity::class.java)
            .setDataAndType(uri,"video/mp4").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            report("foreground-request")
            waitFor("打开本地文件")
            app.startActivity(intent)
            click("播放传入的文件")
            waitFor("确认文件来源")
            runner.runOnMainSync { check(currentPlayer() == null) }
            click("取消")
            waitFor("播放传入的文件")
            runner.runOnMainSync { check(currentPlayer() == null) }
            click("播放传入的文件")
            click("继续打开")
            var frames = 0
            var audio = 0
            var position = 0L
            val until = SystemClock.elapsedRealtime() + 17000
            while (SystemClock.elapsedRealtime() < until) {
                runner.runOnMainSync {
                    val player = currentPlayer() ?: return@runOnMainSync
                    player.volume=0f
                    frames = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                    audio = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                    position = player.currentPosition
                }
                if (frames >= 10 && audio >= 12 && position >= 1300L) break
                SystemClock.sleep(80)
            }
            report("reading offlineFrames=$frames offlineAudio=$audio position=$position")
            check(frames >= 10 && audio >= 12 && position >= 1300L)
            check(!DirectoryForeground.available() && !CinemaData.ready && !LegalAccess.allowed(app))
            check(!EmojiCompat.isConfigured())
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            waitFor("打开本地文件")
        } finally { check(sample.delete() || !sample.exists()) }
    }

    @Test fun firstUse() {
        val mode = args.getString("verifyReading")
        assumeTrue(mode in listOf("decline","resume","accept","ready","noticeOffline","noticeReady"))
        check(BuildConfig.DEBUG && app.packageName in setOf("cn.liuguang.cinema.transportqa.debug",
            "cn.liuguang.cinema.qa.debug","cn.liuguang.cinema.sitelinkqa.debug",
            "cn.liuguang.cinema.loginqa.debug","cn.liuguang.cinema.inventoryqa.debug"))
        if (args.getString("priorNoticeFixture") == "1") {
            // Disposable guest only. Retain the real agreement digest and
            // decision from the previous UI step. Change just the old receipt.
            check(app.packageName == "cn.liuguang.cinema.qa.debug" &&
                android.os.Build.HARDWARE == "ranchu" && android.os.Build.FINGERPRINT.contains("sdk"))
            val before = when (mode) {
                "noticeOffline" -> Reading.Offline
                "noticeReady" -> Reading.Ready
                else -> error("Only an isolated notice upgrade may use a previous receipt")
            }
            check(LegalAccess.stage(app) == before)
            val target = android.util.AtomicFile(java.io.File(app.noBackupFilesDir,"legal-decision-v1"))
            val prior = target.readFully().decodeToString()
            val updated = "0".repeat(64) + "|" + prior.substringAfter('|')
            val opened = target.startWrite()
            try {
                opened.write(updated.toByteArray())
                target.finishWrite(opened)
            } catch (e: Exception) {
                target.failWrite(opened)
                throw e
            }
        }
        if (mode in listOf("decline","noticeOffline","noticeReady")) check(LegalAccess.stage(app) == Reading.Notice)
        if (mode == "resume") check(LegalAccess.stage(app) == Reading.Offline)
        if (mode == "ready") check(LegalAccess.allowed(app))
        report("foreground-request")
        if (args.getString("externalLaunch") != "1")
            app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        if (LegalAccess.stage(app) == Reading.Notice) {
            cooled("已阅",Reading.Notice)
            click("已阅")
            finishNotice()
        }
        if (mode == "noticeReady") check(LegalAccess.allowed(app))
        if (mode == "noticeOffline") check(LegalAccess.stage(app) == Reading.Offline)
        if (mode == "decline") check(LegalAccess.stage(app) == Reading.Agreement)
        if (LegalAccess.stage(app) == Reading.Offline) {
            waitFor("打开本地文件")
            check(!DirectoryForeground.available() && !CinemaData.ready)
            checkOfflineWidgets()
            if (mode == "noticeOffline") {
                check(!EmojiCompat.isConfigured())
                report("reading noticeChanged=true refusalPreserved=true online=false")
                return
            }
            check(mode == "resume") { "An existing refusal can only be changed by the resume scenario" }
            cancelOfflineLaunch()
            showOfflineAction("重新阅读用户协议")
            click("重新阅读用户协议")
        }
        if (!LegalAccess.allowed(app)) {
            if (mode == "decline") {
                check(!control(waitFor("同意",true)).isEnabled && control(waitFor("不同意")).isEnabled)
                click("不同意")
                stage(Reading.Offline)
                waitFor("打开本地文件")
                checkOfflineWidgets()
                showOfflineAction("查看已下载媒体")
                click("查看已下载媒体")
                waitFor("返回离线首页")
                click("返回离线首页")
                showOfflineAction("重新阅读用户协议")
                check(!CinemaData.ready && !DirectoryForeground.available() && !LegalAccess.allowed(app))
                check(!EmojiCompat.isConfigured())
                report("reading offline=true localFiles=true downloads=true online=false immediateDecline=true")
                return
            }
            cooled("同意",Reading.Agreement)
            click("同意")
        }
        stage(Reading.Ready)
        val until = SystemClock.elapsedRealtime() + 20_000
        while (!DirectoryForeground.available() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
        check(CinemaData.ready && DirectoryForeground.available() && EmojiCompat.isConfigured())
        if (mode == "resume") {
            runner.runOnMainSync {
                val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<MainActivity>().single()
                check(activity.intent.action == null && activity.intent.data == null)
                check(!activity.model.preparingPlayback && activity.model.playback == null)
            }
            report("reading cancelledLaunchCleared=true")
        }
        report("reading ready=true mode=$mode")
    }
}
