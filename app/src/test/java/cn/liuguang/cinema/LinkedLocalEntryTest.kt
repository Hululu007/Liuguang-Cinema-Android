package cn.liuguang.cinema

import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.link.LinkedLocalEntry
import cn.liuguang.cinema.link.LinkedLocalEntry.Receipt
import cn.liuguang.cinema.ui.SpiderActionRequest
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LinkedLocalEntryTest {
    private var clock = 42L
    private val queue = LinkedLocalEntry { clock }
    private val owner = Any()
    private val card = SpiderActionRequest(Site("repo","id","设置",3,"csp_Demo","https://example.org/test.jar"),
        "工具","""{"type":"msg","actionId":"local-only","msg":"请在应用内操作"}""")

    @Test fun foregroundAcceptsJustTheOriginalCardOnce() = runBlocking {
        val reply = async(start = CoroutineStart.UNDISPATCHED) { queue.offer(owner,card) { true } }
        val note = checkNotNull(queue.pending.value)
        assertFalse(note.toString().contains("local-only"))
        assertEquals(Receipt.Busy,queue.offer(Any(),card) { true })
        assertFalse(queue.take(note,false) { error("background open") })
        assertSame(note,queue.pending.value)
        assertTrue(queue.take(note,true) { it === card })
        assertFalse(queue.take(note,true) { error("duplicate open") })
        assertEquals(Receipt.Taken,reply.await())
        assertNull(queue.pending.value)
    }

    @Test fun cancellationDisconnectAndOldCallbacksAreIsolated() = runBlocking {
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { queue.offer(owner,card) { true } }
        val old = checkNotNull(queue.pending.value)
        cancelled.cancelAndJoin()
        assertNull(queue.pending.value)
        val fresh = Any()
        val next = async(start = CoroutineStart.UNDISPATCHED) { queue.offer(fresh,card) { true } }
        val current = checkNotNull(queue.pending.value)
        queue.clear(owner)
        queue.decline(old)
        assertFalse(queue.take(old,true) { error("stale open") })
        assertSame(current,queue.pending.value)
        queue.clear(fresh)
        assertEquals(Receipt.Expired,next.await())
        assertNull(queue.pending.value)
    }

    @Test fun declineRevocationAndTimeoutNeverOpenTheEntry() = runBlocking {
        var allowed = true
        repeat(3) { step ->
            val result = async(start = CoroutineStart.UNDISPATCHED) { queue.offer(owner,card) { allowed } }
            val note = checkNotNull(queue.pending.value)
            when (step) {
                0 -> queue.decline(note)
                1 -> clock += LinkedLocalEntry.LIFETIME
                else -> allowed = false
            }
            assertFalse(queue.take(note,true) { error("expired open") })
            assertEquals(if (step == 0) Receipt.Declined else Receipt.Expired,result.await())
            assertNull(queue.pending.value)
        }
    }
}
