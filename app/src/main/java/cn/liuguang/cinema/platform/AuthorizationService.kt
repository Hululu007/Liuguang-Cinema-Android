package cn.liuguang.cinema.platform

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.catalog.DirectoryDialogActivity
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.LoginSite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded, user-initiated handoff. No credentials, challenge URLs or account names in IPC.
 * The owning page still performs verification and cancels on navigation, timeout or refresh.
 */
internal class AuthorizationService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var owner: Request? = null
    private var start = 0
    private var shown: AuthorizationTimeline.State? = null
    private var lastPosted = 0L
    private var enhanced = false
    private var privateMode = false
    private var standardProgress: Boolean? = null
    private val refresh = Runnable { update() }
    private val expiry = Runnable { finish() }

    private class Request(val id: Long, val site: LoginSite, val timeline: AuthorizationTimeline,
                          val nativeWindow: Boolean, val beforePost: ((AuthorizationPhase,Notification) -> Unit)?) {
        val ready = CompletableDeferred<Boolean>()
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val next = active
        if (next == null || next.id != intent?.getLongExtra("request",0L)) {
            if (next == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        owner = next
        start = startId
        live = this
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(expiry)
        shown = null
        try {
            NotificationChannels.ensure(this)
            update(initial=true)
            // State updates never restart the short-service timeout.
            handler.postDelayed(expiry,WATCH_MS)
            trace(this,"waiting")
            next.ready.complete(true)
        } catch (_: RuntimeException) {
            trace(this,"service_unavailable")
            finish()
        }
        return START_NOT_STICKY
    }

    private fun notification(request: Request, state: AuthorizationTimeline.State,
                             now: Long, privacy: Boolean, decorate: Boolean): Notification {
        val payload = if (privacy) FocusIslandNotifier.authPendingPayload("").copy(
            title="流光影院",content="返回应用查看进度",state="正在处理",smallText="正在处理")
            else FocusIslandNotifier.authPendingPayload(request.site.clientName,state)
        // MainActivity uses singleTask. Bringing it to the front during a
        // native QR handoff would pop the site's dialog. Restore the existing
        // directory Activity without passing its private ticket through IPC.
        val destination = if (request.nativeWindow) Intent(this,DirectoryDialogActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) else Intent(this,MainActivity::class.java)
        val open = PendingIntent.getActivity(this,if (request.nativeWindow) 71 else 70,
            destination.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val remaining = if (privacy) null else request.timeline.remaining(now)
        fun build(progressStyle: Boolean): Notification {
            val builder = Notification.Builder(this,NotificationChannels.AUTH_PENDING)
                .setSmallIcon(FocusIslandNotifier.icon(payload))
                .setColor(FocusIslandNotifier.tone(payload).argb)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setLocalOnly(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentTitle(payload.title).setContentText(payload.content)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            if (remaining != null && remaining > 0L) {
                builder.setWhen(System.currentTimeMillis()+remaining)
                    .setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
            } else builder.setShowWhen(false)
            if (Build.VERSION.SDK_INT >= 31)
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            if (decorate) FocusIslandNotifier.apply(this,builder,payload,useProgressStyle=progressStyle)
            if (!progressStyle && payload.indeterminate) builder.setProgress(0,0,true)
            return builder.build()
        }
        val notice = build(decorate && standardProgress != true)
        if (Build.VERSION.SDK_INT >= 36 && decorate && standardProgress == null &&
            FocusIslandNotifier.requestPromotion(payload)) {
            // Both are public system templates. Compare once per service without
            // posting a trial notification or changing the user's preferences.
            standardProgress = false
            if (runCatching { notice.hasPromotableCharacteristics() }.getOrNull() == false) {
                val plain = build(false)
                if (runCatching { plain.hasPromotableCharacteristics() }.getOrNull() == true) {
                    standardProgress = true
                    return plain
                }
            }
        }
        return notice
    }

    private fun update(initial: Boolean = false) {
        val request = owner ?: return
        if (request !== active || live !== this) return
        handler.removeCallbacks(refresh)
        val now = SystemClock.elapsedRealtime()
        if (!initial && now-request.timeline.started >= WATCH_MS) { finish(); return }
        val store = CinemaData.vault
        val privacy = store.flag("private")
        val decorate = !privacy && FocusIslandNotifier.isEnabled(store)
        val state = request.timeline.state(now)
        val dirty = initial || privateMode != privacy || enhanced != decorate || !privacy && shown != state
        val deferred = if (initial || privacy != privateMode) 0L else (lastPosted+650L-now).coerceAtLeast(0)
        if (dirty && deferred == 0L) {
            try {
                val notice = notification(request,state,now,privacy,decorate)
                if (BuildConfig.DEBUG) request.beforePost?.invoke(state.phase,notice)
                if (initial) startForeground(PENDING_ID,notice)
                else getSystemService(NotificationManager::class.java).notify(PENDING_ID,notice)
                shown = state
                enhanced = decorate
                privateMode = privacy
                lastPosted = now
            } catch (e: RuntimeException) {
                if (initial) throw e
                trace(this,"update_unavailable")
            }
        }
        // Wake only to detect a missing provider response, changed privacy,
        // or expiry bucket. Identical states do not cause IPC or re-alerts.
        handler.postDelayed(refresh,if (dirty && deferred != 0L) deferred else 1000L)
    }

    private fun finish() {
        clearOwner()
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(expiry)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(start)
    }

    private fun clearOwner() {
        val request = owner
        owner = null
        if (live === this) live = null
        if (active === request) active = null
        request?.ready?.complete(false)
    }

    override fun onTimeout(startId: Int) { if (startId == start) finish() }
    override fun onTimeout(startId: Int, fgsType: Int) { if (startId == start) finish() }
    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(expiry)
        clearOwner()
        super.onDestroy()
    }

    /** Main-thread handle scoped to one challenge. Disposing an old page cannot stop a new login. */
    class Watch(context: Context, private val site: LoginSite, private val nativeWindow: Boolean = false) {
        private val app = context.applicationContext
        private val createdAt = sequence
        @Volatile private var request: Request? = null
        @androidx.annotation.VisibleForTesting
        internal var beforePost: ((AuthorizationPhase,Notification) -> Unit)? = null

        // Start while the user is still on the visible page. Do not promise Android
        // a foreground-service start that a fast cancel can invalidate before onStartCommand.
        // Wait for actual promotion before switching apps. No restart, no orphan timeouts.
        suspend fun begin(phase: AuthorizationPhase = AuthorizationPhase.WAITING, remainingMs: Long? = null): Boolean {
            check(Looper.myLooper() == Looper.getMainLooper())
            request?.takeIf { it === active }?.let { return it.ready.await() }
            val previous = active
            val next = Request(++sequence,site,AuthorizationTimeline(phase,SystemClock.elapsedRealtime(),remainingMs),
                nativeWindow,if (BuildConfig.DEBUG) beforePost else null)
            request = next
            active = next
            previous?.ready?.complete(false)
            FocusIslandNotifier.cancelAuthCompleteIsland(app)
            val started = try {
                app.startService(Intent(app,AuthorizationService::class.java)
                    .putExtra("request",next.id)) != null
            } catch (_: RuntimeException) { false }
            var ok = false
            try {
                ok = started && withTimeoutOrNull(2_000) { next.ready.await() } == true && active === next
                return ok
            } finally {
                if (!ok && active === next) {
                    trace(app,"service_unavailable")
                    stop(next)
                }
            }
        }

        /** Dispatch finite state only. Capture the exact request before hopping
         * to Main so a queued signal cannot affect a later scan. */
        fun update(phase: AuthorizationPhase) {
            val current = request ?: return
            val now = SystemClock.elapsedRealtime()
            val apply = Runnable {
                if (request !== current || active !== current) return@Runnable
                current.timeline.accept(phase,now)
                live?.takeIf { it.owner === current }?.update()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else main.post(apply)
        }

        /** A returned result can still arrive after shortService stops. Only
         * the latest unclosed handoff is allowed to post a terminal notice. */
        fun complete(allowIdle: Boolean = false, notify: () -> Unit): Boolean {
            val current = request
            // A user can scan the built-in code on a second device, without
            // launching a client. Do not displace another page's watch.
            if (current == null) {
                if (!allowIdle || createdAt != sequence || active != null) return false
            } else if (current.id != sequence) return false
            close()
            notify()
            return true
        }

        private fun stop(current: Request) {
            if (active !== current) return
            active = null
            current.ready.complete(false)
            val service = live
            if (service?.owner === current) service.finish()
            else runCatching { app.stopService(Intent(app,AuthorizationService::class.java)) }
        }

        fun close() {
            val current = request ?: return
            request = null
            stop(current)
        }
    }
    companion object {
        const val PENDING_ID = 41770
        private const val WATCH_MS = 160_000L
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private var sequence = 0L
        private var active: Request? = null
        private var live: AuthorizationService? = null
        fun trace(context: Context, event: String) {
            if (BuildConfig.DEBUG && context.packageName.endsWith(".loginqa.debug"))
                android.util.Log.d("LoginQA",event)
        }
    }
}
