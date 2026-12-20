package cn.liuguang.cinema

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.platform.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** Controlled service events, actual Android notification delivery. Neither
 * a real login nor proof of physical island rendering. Never read another
 * app's notifications, change permissions or modify the user's settings. */
class AuthorizationNotificationDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private fun report(value: String) =
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $value\n") })

    private fun checkTarget() {
        assumeTrue(args.getString("verifyAuthUpdates") == "1")
        check(BuildConfig.DEBUG && app.packageName in setOf(
            "cn.liuguang.cinema.sitelinkqa.debug","cn.liuguang.cinema.loginqa.debug",
            "cn.liuguang.cinema.transportqa.debug"))
    }

    /** No notification text, content intent, package names, keys or raw extras. */
    private data class Shape(
        val style: String, val title: Boolean, val ongoing: Boolean, val summary: Boolean,
        val custom: Boolean, val colorized: Boolean, val requested: Boolean,
        val eligible: Boolean?, val promoted: Boolean?, val foreground: Boolean,
        val island: Boolean
    ) {
        val publicShape get() = title && ongoing && !summary && !custom && !colorized && requested &&
            style in setOf("standard","progress","bigText")
        fun fields() = "style=$style title=$title ongoing=$ongoing summary=$summary custom=$custom " +
            "colorized=$colorized requested=$requested publicShape=$publicShape eligible=$eligible " +
            "promoted=$promoted foreground=$foreground island=$island"
    }

    @Suppress("DEPRECATION")
    private fun shape(notice: Notification): Shape {
        fun views(n: Notification) = n.contentView != null || n.bigContentView != null || n.headsUpContentView != null
        val extras = notice.extras
        val style = when (extras.getString(Notification.EXTRA_TEMPLATE)) {
            null,"" -> "standard"
            "android.app.Notification\$ProgressStyle" -> "progress"
            "android.app.Notification\$BigTextStyle" -> "bigText"
            else -> "other"
        }
        return Shape(style,!extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrEmpty(),
            notice.flags and Notification.FLAG_ONGOING_EVENT != 0,
            notice.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            views(notice) || notice.publicVersion?.let(::views) == true,
            extras.getBoolean(Notification.EXTRA_COLORIZED),
            extras.getBoolean(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING),
            if (Build.VERSION.SDK_INT >= 36) notice.hasPromotableCharacteristics() else null,
            if (Build.VERSION.SDK_INT >= 36) notice.flags and Notification.FLAG_PROMOTED_ONGOING != 0 else null,
            notice.flags and Notification.FLAG_FOREGROUND_SERVICE != 0,
            extras.containsKey(FocusIslandNotifier.EXTRA_PARAM))
    }

    /** Only structural checks in memory. None of the controls can be posted.
     * Old Android 16 branches used the opposite background criterion. The
     * comparison diagnoses this, and never feeds a production style choice. */
    @Test fun promotionShapeMatrix() {
        checkTarget()
        assumeTrue(Build.VERSION.SDK_INT >= 36)
        if (Build.VERSION.SDK_INT < 36) return
        fun evaluate(style: String, requested: Boolean = true, colored: Boolean = false): Shape {
            val builder = Notification.Builder(app,NotificationChannels.AUTH_PENDING)
                .setSmallIcon(R.drawable.notify_scan).setContentTitle("授权进度").setContentText("等待扫码")
                .setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS)
                .setColorized(colored).addExtras(Bundle().apply {
                    putBoolean(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING,requested)
                })
            when (style) {
                "progress" -> builder.setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
                "standard" -> builder.setProgress(0,0,true)
            }
            return shape(builder.build())
        }
        val bare = evaluate("bare")
        val plain = evaluate("standard")
        val rich = evaluate("progress")
        val noRequest = evaluate("bare",requested=false)
        val historical = evaluate("bare",requested=false,colored=true)
        check(bare.publicShape && plain.publicShape && rich.publicShape)
        check(!noRequest.publicShape && !historical.publicShape)
        report("auth shapeControl posted=false sdk=${Build.VERSION.SDK_INT} " +
            "bare=${bare.eligible} standard=${plain.eligible} progress=${rich.eligible} " +
            "noRequest=${noRequest.eligible} historicalColorOnly=${historical.eligible}")
    }

    @Test fun nativeIconsAndSilentFallbacks() {
        checkTarget()
        val glyphs = listOf(R.drawable.notification,R.drawable.notify_scan,R.drawable.notify_confirm,
            R.drawable.notify_verify,R.drawable.notify_warning,R.drawable.notify_done,R.drawable.notify_link,
            R.drawable.notify_download,R.drawable.notify_pause)
        for (resource in glyphs) {
            val bitmap = Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888)
            try {
                checkNotNull(app.getDrawable(resource)).apply {
                    setBounds(0,0,96,96)
                    draw(Canvas(bitmap))
                }
                val pixels = IntArray(96*96)
                bitmap.getPixels(pixels,0,96,0,0,96,96)
                check(pixels.count { (it ushr 24) > 128 } in 850..7200)
            } finally { bitmap.recycle() }
        }
        val active = FocusIslandNotifier.downloadPayload("离线样例",3,10)
        val base = Notification.Builder(app,NotificationChannels.DOWNLOADS)
            .setSmallIcon(R.drawable.notify_download).setContentTitle("离线下载").setProgress(100,30,false).build()
        val hidden = FocusIslandNotifier.downloadNotification(app,null,base,active,false)
        check(hidden.channelId == NotificationChannels.DOWNLOADS)
        check(hidden.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "离线下载")
        check(hidden.actions.single().title.toString() == "暂停下载")
        check(!hidden.extras.containsKey(FocusIslandNotifier.EXTRA_PARAM))
        val samples = listOf(active to true,
            FocusIslandNotifier.downloadPayload("离线样例",3,10,paused=true) to false,
            FocusIslandNotifier.downloadPayload("离线样例",10,10) to false,
            FocusIslandNotifier.linkPayload(false,"正在连接电脑") to true,
            FocusIslandNotifier.linkPayload(true,"已连接电脑") to false,
            FocusIslandNotifier.authCompletePayload("测试") to false,
            FocusIslandNotifier.authPendingPayload("测试") to true)
        for ((payload,promote) in samples) {
            val builder = Notification.Builder(app,payload.channel)
                .setSmallIcon(FocusIslandNotifier.icon(payload)).setContentTitle(payload.title)
                .setContentText(payload.content).setOngoing(promote)
            FocusIslandNotifier.apply(app,builder,payload,useProgressStyle=true)
            val notice = builder.build()
            check(notice.extras.getBundle(FocusIslandNotifier.EXTRA_PICS)?.containsKey("miui.focus.pic_app") == true)
            check(notice.extras.getBoolean(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING) ==
                (Build.VERSION.SDK_INT >= 36 && promote))
        }
        report("auth vectorIcons=${glyphs.size} built=${samples.size} privateDownload=true posted=false")
    }

    private suspend fun setup() {
        checkTarget()
        if (!DirectoryForeground.available()) {
            report("foreground-request")
            app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        withTimeout(30_000) { while (!DirectoryForeground.available()) delay(100) }
        report("foreground-ready")
        NotificationChannels.ensure(app)
        val enabled = manager.areNotificationsEnabled()
        val pending = manager.getNotificationChannel(NotificationChannels.AUTH_PENDING)?.importance ?: 0
        val result = manager.getNotificationChannel(NotificationChannels.AUTH)?.importance ?: 0
        val enhanced = FocusIslandNotifier.isEnabled(CinemaData.vault)
        val focus = SystemIntegration.focusAllowed(app)
        val promoted = SystemIntegration.promotedAllowed(app)
        @Suppress("DEPRECATION")
        val declared = app.packageManager.getPackageInfo(app.packageName,PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.contains("android.permission.POST_PROMOTED_NOTIFICATIONS") == true
        report("auth controlled=true enabled=$enabled pendingChannel=$pending resultChannel=$result " +
            "enhanced=$enhanced focusAllowed=$focus promotedAllowed=$promoted promotionDeclared=$declared")
        assumeTrue("Notification permission or a channel is off",enabled && pending > 0 && result > 0)
        check(!CinemaData.vault.flag("private"))
        check(manager.activeNotifications.none {
            it.id == AuthorizationService.PENDING_ID || it.id == FocusIslandNotifier.AUTH_ISLAND_ID
        })
    }

    private suspend fun delivered(id: Int, expected: String): StatusBarNotification {
        val until = SystemClock.elapsedRealtime()+5500L
        while (SystemClock.elapsedRealtime() < until) {
            val row = manager.activeNotifications.singleOrNull { it.id == id }
            if (row?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == expected)
                return row
            delay(80)
        }
        error("Expected authorization update not delivered")
    }

    /** Opt-in check of the exact expected label in SystemUI. Accessibility
     * may expose a drawer or heads-up card. This does not identify an island. */
    private fun systemLabel(expected: String): Boolean? {
        if (args.getString("observeAuthSurface") != "1") return null
        val automation = runner.uiAutomation
        val original = automation.serviceInfo.flags
        return try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = original or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            automation.windows.any { window ->
                val root = window.root ?: return@any false
                root.packageName == "com.android.systemui" &&
                    root.findAccessibilityNodeInfosByText(expected).any { node ->
                        node.isVisibleToUser && (node.text?.toString() == expected || node.contentDescription?.toString() == expected)
                    }
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = original }
        }
    }

    @Test fun sameWatchTransitionsAndReplacement() {
        runBlocking {
            setup()
            val first = AuthorizationService.Watch(app,LoginSite.UC)
            val next = AuthorizationService.Watch(app,LoginSite.BAIDU)
            val timed = AuthorizationService.Watch(app,LoginSite.UC)
            val built = ConcurrentHashMap<AuthorizationPhase,Shape>()
            first.beforePost = { phase,notice -> built[phase] = shape(notice) }
            next.beforePost = first.beforePost
            timed.beforePost = first.beforePost
            val enhanced = FocusIslandNotifier.isEnabled(CinemaData.vault)
            val hold = args.getString("holdAuthNoticeMs")?.toLongOrNull()?.coerceIn(0,12_000) ?: 0L
            var key: String? = null
            suspend fun read(site: LoginSite,phase: AuthorizationPhase,whenStarted: Long) {
                val title = "${site.clientName} · ${phase.label}"
                val row = delivered(AuthorizationService.PENDING_ID,title)
                val latency = SystemClock.elapsedRealtime()-whenStarted
                if (key == null) key = row.key else check(row.key == key)
                val notice = row.notification
                check(notice.contentIntent != null && notice.channelId == NotificationChannels.AUTH_PENDING)
                check(notice.visibility == Notification.VISIBILITY_PRIVATE)
                check(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                check(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
                val payload = FocusIslandNotifier.authPendingPayload(site.clientName,AuthorizationTimeline.State(phase,null))
                check(notice.smallIcon?.resId == FocusIslandNotifier.icon(payload))
                val param = notice.extras.getString(FocusIslandNotifier.EXTRA_PARAM)
                if (param != null) {
                    val v2 = JSONObject(param).getJSONObject("param_v2")
                    check(v2.getJSONObject("baseInfo").getString("title") == title)
                    check(v2.getJSONObject("param_island").getJSONObject("bigIslandArea").getString("state") == phase.label)
                }
                if (!enhanced) check(param == null)
                val before = checkNotNull(built[phase])
                val after = shape(notice)
                report("auth phase=${phase.name} point=beforePost ${before.fields()}")
                report("auth phase=${phase.name} point=received ${after.fields()}")
                check(before.requested == (enhanced && Build.VERSION.SDK_INT >= 36))
                if (before.requested) check(before.publicShape && before.promoted == false)
                report("auth phase=${phase.name} delivered=true latencyMs=$latency updateKey=true " +
                    "hasIslandParam=${param != null} requested=${after.requested} eligible=${after.eligible} promoted=${after.promoted}")
                if (hold > 0 && phase in setOf(AuthorizationPhase.ALBUM,AuthorizationPhase.SCANNED,AuthorizationPhase.REPEAT))
                    delay(hold)
                systemLabel(title)?.let { report("auth phase=${phase.name} systemUiLabel=$it islandVerified=false") }
            }
            try {
                var started = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) { check(first.begin(AuthorizationPhase.ALBUM,150_000L)) }
                read(LoginSite.UC,AuthorizationPhase.ALBUM,started)
                for (phase in listOf(AuthorizationPhase.SCANNED,AuthorizationPhase.RETRYING,AuthorizationPhase.VERIFYING)) {
                    started = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) {
                        first.update(phase)
                        if (phase == AuthorizationPhase.SCANNED) first.update(AuthorizationPhase.WAITING)
                    }
                    read(LoginSite.UC,phase,started)
                }
                started = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) {
                    check(next.begin(AuthorizationPhase.REPEAT,90_000L))
                    first.update(AuthorizationPhase.SAVING)
                    check(!first.complete { error("Replaced watch posted a result") })
                    first.close()
                }
                read(LoginSite.BAIDU,AuthorizationPhase.REPEAT,started)
                withContext(Dispatchers.Main) {
                    check(next.complete {
                        FocusIslandNotifier.showAuthFailureIsland(app,CinemaData.vault,"通知测试",expired=true)
                    })
                    next.update(AuthorizationPhase.WAITING)
                    check(!next.complete { error("Duplicate result") })
                }
                val done = delivered(FocusIslandNotifier.AUTH_ISLAND_ID,"通知测试 · 二维码已过期")
                check(done.notification.channelId == NotificationChannels.AUTH)
                check(done.notification.smallIcon?.resId == R.drawable.notify_warning)
                check(!done.notification.extras.getBoolean(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING))
                delay(1500)
                check(manager.activeNotifications.none { it.id == AuthorizationService.PENDING_ID })
                report("auth replaced=true staleBlocked=true expired=true pending=0")

                // A local QR deadline is independent of the provider's result.
                // Retire the scan prompt, but never invent a rejection or login.
                withContext(Dispatchers.Main) { check(timed.begin(AuthorizationPhase.WAITING,3000L)) }
                val client = LoginSite.UC.clientName
                val scan = delivered(AuthorizationService.PENDING_ID,"$client · 等待扫码")
                val waiting = delivered(AuthorizationService.PENDING_ID,"$client · 等待授权结果")
                check(scan.key == waiting.key)
                val before = checkNotNull(built[AuthorizationPhase.WAITING])
                val after = shape(waiting.notification)
                report("auth deadline=true point=beforePost ${before.fields()}")
                report("auth deadline=true point=received ${after.fields()}")
                check(before.ongoing && !before.requested)
                check(after.ongoing && !after.requested && after.promoted != true)
                check(!waiting.notification.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
                check(manager.activeNotifications.none { it.id == FocusIslandNotifier.AUTH_ISLAND_ID })
                report("auth deadline=true sameKey=true requested=false countdown=false terminal=false")
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    first.close()
                    next.close()
                    timed.close()
                    FocusIslandNotifier.cancelAuthCompleteIsland(app)
                }
            }
        }
    }
}
