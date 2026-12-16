package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CatalogMemoTest {
    private val page = CatalogPage(films = listOf(Film("a","42","灯塔")))
    private val key = CatalogMemo.Key("a",1,CatalogRequest("detail","42"))

    @Test fun oneReadUntilExpiryAndRefreshRespectsBoundaries() = runBlocking {
        var tick = 0L
        val memo = CatalogMemo { tick }
        var calls = 0
        suspend fun fetch(): CatalogPage { calls++; return page }
        memo.read(key,fetch = ::fetch)
        memo.read(key,fetch = ::fetch)
        assertEquals(1,calls)
        memo.read(key.copy(site = "b"),fetch = ::fetch)
        memo.read(key.copy(generation = 2),fetch = ::fetch)
        memo.read(key,reload = true,fetch = ::fetch)
        assertEquals(4,calls)
        tick += 120_001L
        memo.read(key,fetch = ::fetch)
        assertEquals(5,calls)
        memo.invalidate()
        memo.read(key,fetch = ::fetch)
        assertEquals(6,calls)
    }

    @Test fun sharedReadSurvivesOneCancellationAndNeverWritesBackAfterInvalidation() = runBlocking {
        val memo = CatalogMemo()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { memo.read(key) {
            entered.complete(Unit)
            release.await()
            page
        } }
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { memo.read(key) { error("duplicated read") } }
        first.cancelAndJoin()
        memo.invalidate()
        val replacement = page.copy(page = 3)
        memo.read(key) { replacement }
        release.complete(Unit)
        assertEquals(page,second.await())
        assertEquals(replacement,memo.read(key) { error("fresh value replaced") })
    }

    @Test fun lastWaiterCancelsAndEmptyOrFailedResultsNeverStick() = runBlocking {
        val memo = CatalogMemo()
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val reader = async { memo.read(key) {
            try { started.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
        } }
        started.await()
        reader.cancelAndJoin()
        withTimeout(2000) { stopped.await() }
        assertTrue(runCatching { memo.read(key) { error("failed") } }.isFailure)
        assertTrue(memo.read(key) { CatalogPage() }.films.isEmpty())
        assertEquals(page,memo.read(key) { page })
    }
}
