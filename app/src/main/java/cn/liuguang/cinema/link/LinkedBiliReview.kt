package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.BiliDirectory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One foreground, user-initiated review per authenticated connection.
 * Never retain a frame, a component command, a challenge URL or a cookie. */
internal class LinkedBiliReview(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    class Notice internal constructor(
        internal val session: Any, val query: String, val video: String,
        internal val expires: Long, internal val allowed: () -> Boolean
    )

    private val state = MutableStateFlow<Notice?>(null)
    val pending = state.asStateFlow()
    private var expiry: Job? = null

    fun current(item: Notice): Boolean = state.value === item && now() < item.expires &&
        item.allowed() && state.value === item

    fun offer(scope: CoroutineScope, session: Any, search: String, video: String,
              privacy: LinkedPrivacy, allowed: () -> Boolean): Boolean {
        if (!scope.isActive || !allowed()) return false
        val id = BiliDirectory.verificationVideo(video).takeUnless(privacy::confidential).orEmpty()
        val term = search.trim().takeIf { id.isEmpty() && it.length in 1..128 &&
            it.all { c -> c.isLetterOrDigit() || c in " -_·，。+（）()、" } && !privacy.confidential(it) }.orEmpty()
        val item = synchronized(this) {
            val previous = state.value
            if (previous != null && previous.session === session && now() < previous.expires) {
                // Concurrent search results must not replace an open verification.
                return previous.query == term && previous.video == id
            }
            if (!allowed()) return false
            expiry?.cancel()
            val notice = Notice(session, term, id, now() + LIFETIME, allowed)
            state.value = notice
            expiry = scope.launch {
                delay(LIFETIME)
                remove(notice)
            }
            notice
        }
        if (current(item)) return true
        remove(item)
        return false
    }

    @Synchronized fun remove(item: Notice) {
        if (state.value !== item) return
        state.value = null
        expiry?.cancel()
        expiry = null
    }

    @Synchronized fun clear(session: Any) {
        state.value?.takeIf { it.session === session }?.let(::remove)
    }

    companion object { const val LIFETIME = 180_000L }
}
