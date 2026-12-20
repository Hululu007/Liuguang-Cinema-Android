package cn.liuguang.cinema.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** One short-lived account candidate from an already confirmed QR or a
 * manually supplied session. Never persist it, give it to WebView, put it
 * in a thrown exception or replace the active login before official review. */
internal class PendingBiliLogin(session: String, csrf: String = "",
                                private val clock: () -> Long = { System.nanoTime()/1_000_000 }) {
    private val deadline = clock() + 180_000L
    private val result = CompletableDeferred<LoginStep.Bili?>()
    private var login = session
    private var writeProof = csrf
    private var accepted: LoginStep.Bili? = null
    private var ticket = 0L
    private val awaited = java.util.concurrent.atomic.AtomicBoolean()
    private fun live() = result.isActive && deadline-clock() in 1L..180_000L

    suspend fun review(directory: BiliDirectory, raw: String, agent: String, current: () -> Boolean): Boolean {
        if (!current()) return false
        val (id,account,syncProof) = synchronized(this) {
            if (!live()) return false
            accepted = null
            Triple(++ticket,login,writeProof)
        }
        val verified = directory.checkLogin(raw,agent,account,syncProof) ?: return false
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        return synchronized(this) {
            if (!live() || ticket != id) return false
            accepted = verified
            true
        }
    }

    @Synchronized fun confirm() {
        val value = accepted.takeIf { live() }
        release()
        result.complete(value)
    }

    @Synchronized fun cancel() {
        release()
        result.complete(null)
    }

    private fun release() {
        ++ticket
        login = ""
        writeProof = ""
        accepted = null
    }

    suspend fun await(): LoginStep.Bili {
        check(awaited.compareAndSet(false,true))
        val remaining = deadline-clock()
        try {
            val value = if (remaining in 1L..180_000L) withTimeoutOrNull(remaining) { result.await() } else null
            currentCoroutineContext().ensureActive()
            if (deadline-clock() !in 1L..180_000L) throw UserProblem("本次登录验证已过期，请重新登录")
            return value ?: throw UserProblem("已取消验证，原有账号未变更")
        } finally { cancel() }
    }
}
