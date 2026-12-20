package cn.liuguang.cinema

import cn.liuguang.cinema.link.LinkedBiliReview
import cn.liuguang.cinema.link.LinkedPrivacy
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LinkedBiliReviewTest {
    private val privacy = LinkedPrivacy(setOf("credentialXYZ"))
    private val session = Any()
    private var clock = 1L
    private val review = LinkedBiliReview { clock }
    private fun run(block: CoroutineScope.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try { scope.block() } finally { scope.cancel() }
    }

    @Test fun duplicateCannotStealForegroundOrRefreshLifetime() = run {
        assertTrue(review.offer(this,session,"  科普 视频 ","",privacy) { true })
        val item = requireNotNull(review.pending.value)
        assertEquals("科普 视频",item.query)
        assertFalse(item.toString().contains(item.query))
        clock += 50_000
        assertTrue(review.offer(this,session,"科普 视频","",privacy) { true })
        assertFalse(review.offer(this,session,"other","",privacy) { true })
        assertSame(item,review.pending.value)
        clock = LinkedBiliReview.LIFETIME + 1
        assertFalse(review.current(item))
        assertTrue(review.offer(this,session,"other","",privacy) { true })
        review.remove(item)
        val fresh = requireNotNull(review.pending.value)
        assertTrue(review.current(fresh))
        review.remove(fresh)
        assertNull(review.pending.value)
    }

    @Test fun revokedOrReplacedSessionCannotResume() = run {
        var allowed = true
        assertTrue(review.offer(this,session,"科普","",privacy) { allowed })
        val old = requireNotNull(review.pending.value)
        allowed = false
        assertFalse(review.current(old))
        val next = Any()
        assertTrue(review.offer(this,next,"科普","",privacy) { true })
        val current = requireNotNull(review.pending.value)
        assertFalse(review.offer(this,session,"outdated","",privacy) { false })
        review.clear(session)
        assertTrue(review.current(current))
        assertFalse(review.current(old))
        review.clear(next)
        assertFalse(review.current(current))
        assertNull(review.pending.value)
    }

    @Test fun noUntrustedUrlCredentialOrCommandIsRetained() = run {
        for (query in listOf("credentialXYZ","https://untrusted.example","abc/123","a\nb","a%3D1","1".repeat(129))) {
            assertTrue(review.offer(this,session,query,"https://evil.example/video/av123",privacy) { true })
            val item = requireNotNull(review.pending.value)
            assertEquals("",item.query)
            assertEquals("",item.video)
            review.clear(session)
        }
        assertTrue(review.offer(this,session,"ignore","av123",privacy) { true })
        assertEquals("av123",review.pending.value?.video)
        assertEquals("",review.pending.value?.query)
    }

    @Test fun pendingGrantMustStillExistAtPublication() = run {
        var passes = 0
        assertFalse(review.offer(this,session,"科普","",privacy) { ++passes < 2 })
        assertNull(review.pending.value)
        cancel()
        assertFalse(review.offer(this,session,"科普","",privacy) { true })
        assertNull(review.pending.value)
    }
}
