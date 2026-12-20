package cn.liuguang.cinema.ui

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import cn.liuguang.cinema.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

/** A direct confirmation link may already have been consumed. An explicit
 * second scan from the gallery can use the same pending ticket until expiry. */
internal fun renewChallenge(remaining: Long, launched: Boolean, album: Boolean, saveFirst: Boolean): Boolean =
    when {
        remaining <= 0L -> true
        launched -> !album || !saveFirst
        else -> remaining <= if (saveFirst) 60_000L else 15_000L
    }

/**
 * One explicit, verified client launch per login challenge. A platform request code lets us
 * finish that confirmation screen on success without bringing another task to the front.
 * A client may trampoline to a different task. Its activity result never authenticates a user.
 */
internal class ClientAuthorization(private val activity: Activity) {
    private var request = 0
    private var launchedAt = 0L

    @Suppress("DEPRECATION") // finishActivity needs the platform request code.
    fun launch(intent: Intent) {
        check(request == 0 && !activity.isFinishing && !activity.isDestroyed && intent.component != null)
        val id = next.updateAndGet { if (it >= 0x6fff) 0x4000 else it + 1 }
        activity.startActivityForResult(intent,id)
        request = id
        launchedAt = SystemClock.elapsedRealtime()
        trace("sent")
    }

    fun resumed() {
        if (request != 0) trace("resumed")
        request = 0
    }

    /** Only called after server verification and successful storage, never on cancel/timeout. */
    fun confirmed() {
        val id = request
        request = 0
        if (id == 0 || activity.isDestroyed || activity.isFinishing ||
            SystemClock.elapsedRealtime() - launchedAt !in 0L..195_000L) return
        runCatching { activity.finishActivity(id) }
            .onSuccess { trace("confirmed") }
            .onFailure { trace("return_unavailable") }
    }

    private fun trace(event: String) {
        if (BuildConfig.DEBUG && activity.packageName.endsWith(".loginqa.debug"))
            android.util.Log.d("LoginQA",event)
    }

    private companion object { val next = AtomicInteger(0x4000) }
}
