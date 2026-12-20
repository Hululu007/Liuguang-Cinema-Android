package cn.liuguang.cinema.link

import cn.liuguang.cinema.ui.SpiderActionRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull

/** The original local card stays on this phone. Only a foreground tap may
 * take it into the ordinary local confirmation flow. No remote dispatch. */
internal class LinkedLocalEntry(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Receipt(val message: String) {
        Taken("手机已接手。请在手机查看「在本站继续」并按需确认。尚未确认设置是否生效，完成后请回电脑刷新本站。"),
        Declined("手机已拒绝请求，未执行本站操作。"),
        Expired("手机接力已过期或授权已变化，请重新打开本站。"),
        Busy("手机还有其他待处理请求，请先在手机核对。")
    }

    class Notice internal constructor(val site: String, val title: String)
    private class Pending(val session: Any, val request: SpiderActionRequest, val owner: Job,
                          val expires: Long, val allowed: () -> Boolean) {
        val notice = Notice(request.site.name.take(64),request.title.take(128))
        val result = CompletableDeferred<Receipt>()
    }

    private var slot: Pending? = null
    private val state = MutableStateFlow<Notice?>(null)
    val pending = state.asStateFlow()

    private fun current(item: Pending) = item.owner.isActive && now() < item.expires && item.allowed()

    suspend fun offer(session: Any, request: SpiderActionRequest, allowed: () -> Boolean): Receipt =
        withTimeoutOrNull(LIFETIME) {
            val item = Pending(session,request,coroutineContext.job,now() + LIFETIME,allowed)
            synchronized(this@LinkedLocalEntry) {
                if (!current(item)) return@withTimeoutOrNull Receipt.Expired
                slot?.let { old ->
                    if (current(old)) return@withTimeoutOrNull Receipt.Busy
                    finish(old,Receipt.Expired)
                }
                slot = item
                state.value = item.notice
            }
            try { item.result.await() }
            finally { synchronized(this@LinkedLocalEntry) { finish(item,Receipt.Expired) } }
        } ?: Receipt.Expired

    @Synchronized fun take(notice: Notice, foreground: Boolean, open: (SpiderActionRequest) -> Boolean): Boolean {
        val item = slot?.takeIf { it.notice === notice } ?: return false
        if (!current(item)) { finish(item,Receipt.Expired); return false }
        if (!foreground || !open(item.request)) return false
        finish(item,Receipt.Taken)
        return true
    }

    @Synchronized fun decline(notice: Notice) {
        slot?.takeIf { it.notice === notice }?.let { finish(it,Receipt.Declined) }
    }

    @Synchronized fun clear(session: Any) {
        slot?.takeIf { it.session === session }?.let { finish(it,Receipt.Expired) }
    }

    private fun finish(item: Pending, receipt: Receipt) {
        if (slot !== item) return
        slot = null
        state.value = null
        item.result.complete(receipt)
    }

    companion object { const val LIFETIME = 120_000L }
}
