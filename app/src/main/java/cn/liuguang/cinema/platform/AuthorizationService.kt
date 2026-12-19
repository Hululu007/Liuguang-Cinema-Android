package cn.liuguang.cinema.platform

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.LoginSite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded, user-initiated handoff. No credentials, challenge URLs or account names in IPC.
 * The owning page still performs verification and cancels on navigation, timeout or refresh.
 */
internal class AuthorizationService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var owner = 0
    private val expiry = Runnable { finish() }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getIntExtra("request",0) ?: 0
        if (id == 0 || id != active) {
            if (active == 0) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        owner = id
        try {
            val site = LoginSite.entries.getOrNull(intent?.getIntExtra("site",-1) ?: -1)
            val store = CinemaData.vault
            val privacy = store.flag("private")
            val payload = FocusIslandNotifier.authPendingPayload(if (privacy) "" else site?.clientName.orEmpty())
            NotificationChannels.ensure(this)
            val open = PendingIntent.getActivity(this,70,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val builder = Notification.Builder(this,NotificationChannels.AUTH_PENDING)
                .setSmallIcon(R.drawable.notification)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentTitle(payload.title).setContentText(payload.content)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            if (Build.VERSION.SDK_INT >= 31)
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            if (!privacy && FocusIslandNotifier.isEnabled(store))
                FocusIslandNotifier.apply(this,builder,payload,useProgressStyle=true)
            startForeground(PENDING_ID,builder.build())
            handler.removeCallbacks(expiry)
            handler.postDelayed(expiry,160_000)
            trace(this,"waiting")
            starting?.complete(true)
        } catch (_: RuntimeException) {
            trace(this,"service_unavailable")
            finish()
        }
        return START_NOT_STICKY
    }

    private fun finish() {
        clearOwner()
        handler.removeCallbacks(expiry)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun clearOwner() {
        if (active != owner) return
        active = 0
        starting?.complete(false)
        starting = null
    }

    override fun onTimeout(startId: Int) = finish()
    override fun onTimeout(startId: Int, fgsType: Int) = finish()
    override fun onDestroy() {
        handler.removeCallbacks(expiry)
        clearOwner()
        super.onDestroy()
    }

    /** Main-thread handle scoped to one challenge. Disposing an old page cannot stop a new login. */
    class Watch(context: Context, private val site: LoginSite) {
        private val app = context.applicationContext
        private var id = 0

        // Start while the user is still on the visible page. Do not promise Android
        // a foreground-service start that a fast cancel can invalidate before onStartCommand.
        // Wait for actual promotion before switching apps. No restart, no orphan timeouts.
        suspend fun begin(): Boolean {
            if (id != 0 && active == id) return starting?.await() ?: true
            starting?.complete(false)
            val ready = CompletableDeferred<Boolean>()
            id = ++sequence
            active = id
            starting = ready
            val started = try {
                app.startService(Intent(app,AuthorizationService::class.java)
                    .putExtra("site",site.ordinal).putExtra("request",id)) != null
            } catch (_: RuntimeException) { false }
            var ok = false
            try {
                ok = started && withTimeoutOrNull(2_000) { ready.await() } == true
                return ok
            } finally {
                if (starting === ready) starting = null
                if (!ok) {
                    trace(app,"service_unavailable")
                    close()
                }
            }
        }

        fun close() {
            if (id != 0 && id == active) {
                active = 0
                starting?.complete(false)
                starting = null
                runCatching { app.stopService(Intent(app,AuthorizationService::class.java)) }
            }
            id = 0
        }
    }
    companion object {
        private const val PENDING_ID = 41770
        private var starting: CompletableDeferred<Boolean>? = null
        private var sequence = 0
        private var active = 0
        fun trace(context: Context, event: String) {
            if (BuildConfig.DEBUG && context.packageName.endsWith(".loginqa.debug"))
                android.util.Log.d("LoginQA",event)
        }
    }
}
