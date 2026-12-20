package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CatalogMemoTest {
    private val page = CatalogPage(films = listOf(Film("a","42","灯塔")))
    private val key = CatalogMemo.Key("a",1,CatalogRequest("detail","42"))

    @Test fun settingChangesDiscardBothAudiencesAndRejectPendingReadsOfOnlyThatComponent() = runBlocking {
        val memo = CatalogMemo()
        val home = key.copy(request=CatalogRequest("home"))
        val desktop = home.copy(shared=true)
        val other = home.copy(site="b")
        val changed = CatalogPage(films=listOf(Film("a","43","已更新")))
        memo.read(desktop) { page }
        assertTrue(memo.visiblePages(1,mapOf("a" to 0L)).isEmpty())
        assertEquals("43",memo.read(home) { changed }.films.single().id)
        memo.read(other) { page }
        val started = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val pending = async {
            runCatching { memo.read(key) { started.complete(Unit); done.await(); page } }.exceptionOrNull()
        }
        started.await()
        memo.settingsChanged(setOf("a"))
        assertEquals("43",memo.read(desktop) { changed }.films.single().id)
        assertEquals("42",memo.read(home) { page }.films.single().id)
        assertEquals("42",memo.read(other) { error("Unrelated repository lost its cache") }.films.single().id)
        done.complete(Unit)
        assertTrue(pending.await() is UserProblem)
        assertEquals("43",memo.read(key) { changed }.films.single().id)
    }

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

    @Test fun keyboardBorrowsOnlyFreshPermittedHomeOrCategoryPages() = runBlocking {
        var tick = 0L
        val memo = CatalogMemo { tick }
        val home = key.copy(request=CatalogRequest("home"))
        val category = home.copy(request=CatalogRequest("category","1"),account=9)
        val scope = mapOf("a" to 0L)
        memo.read(key) { page }
        memo.read(key.copy(request=CatalogRequest("search","灯塔"))) { page }
        memo.read(home.copy(site="b")) { page }
        memo.read(home.copy(generation=0)) { page }
        assertTrue(memo.visiblePages(1,scope).isEmpty())
        memo.read(home) { page }
        tick = 1000
        memo.read(category) { page }
        assertEquals(listOf(page.films),memo.visiblePages(1,scope))
        assertTrue(memo.visiblePages(1,mapOf("a" to 8L)).isEmpty())
        tick=120_000
        assertTrue(memo.visiblePages(1,scope).isEmpty())
        assertEquals(listOf(page.films),memo.visiblePages(1,mapOf("a" to 9L)))
        memo.invalidate()
        assertTrue(memo.visiblePages(1,mapOf("a" to 9L)).isEmpty())
    }

    @Test fun refreshOfNativeCategoriesReplacesPendingReadAndJoinsOtherRefreshes() = runBlocking {
        val memo = CatalogMemo()
        val home = key.copy(request = CatalogRequest("home"))
        val old = CatalogPage(categories = listOf(Category("1","旧片单")))
        val fresh = CatalogPage(categories = listOf(Category("2","新片单")))
        val before = CompletableDeferred<Unit>()
        val after = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val read = async { memo.read(home) { started.complete(Unit); before.await(); old } }
        started.await()
        val update = async { memo.read(home,true) { refreshStarted.complete(Unit); after.await(); fresh } }
        withTimeout(3000) { refreshStarted.await() }
        val other = async(start = CoroutineStart.UNDISPATCHED) { memo.read(home,true) { error("duplicate refresh") } }
        after.complete(Unit)
        assertEquals(fresh,update.await())
        assertEquals(fresh,other.await())
        before.complete(Unit)
        assertEquals(old,read.await())
        assertEquals(fresh,memo.read(home) { error("late reply overwrote new categories") })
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

    @Test fun autoEnablingSharesStageThroughApprovalAndBoundsIndependentWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flights = LocalDirectoryFlights(scope,2)
            val active = java.util.concurrent.atomic.AtomicInteger()
            val peak = java.util.concurrent.atomic.AtomicInteger()
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val readers = (1..8).map { index -> async {
                flights.run("jar-$index") {
                    calls.incrementAndGet()
                    val count = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it,count) }
                    if (count == 2) entered.complete(Unit)
                    try { release.await() } finally { active.decrementAndGet() }
                }
            } }
            withTimeout(5000) { entered.await() }
            assertEquals(2,active.get())
            assertEquals(2,calls.get())
            release.complete(Unit)
            readers.awaitAll()
            assertEquals(8,calls.get())
            assertEquals(2,peak.get())
        } finally { scope.cancel() }
    }

    @Test fun autoEnableCancellationDoesNotPruneAnotherWaitersStagedFile() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flights = LocalDirectoryFlights(scope)
            var calls = 0
            var approved = false
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = async(start=CoroutineStart.UNDISPATCHED) {
                flights.run("same-jar") { calls++; entered.complete(Unit); release.await(); approved = true }
            }
            withTimeout(5000) { entered.await() }
            val second = async(start=CoroutineStart.UNDISPATCHED) {
                flights.run("same-jar") { error("duplicate staging") }
            }
            first.cancelAndJoin()
            assertFalse(approved)
            release.complete(Unit)
            withTimeout(5000) { second.await() }
            assertTrue(approved)
            assertEquals(1,calls)
            // Completed flights hold neither a staging request nor a stale digest forever.
            flights.run("same-jar") { calls++ }
            assertEquals(2,calls)
            assertTrue(runCatching { flights.run("failed") { error("offline") } }.isFailure)
            flights.run("failed") { calls++ }
            assertEquals(3,calls)
        } finally { scope.cancel() }
    }

    @Test fun revocationCancelsAutoEnableBeforeItCanApproveAndAllowsRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flights = LocalDirectoryFlights(scope)
            val entered = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            var approved = false
            val reader = async {
                runCatching { flights.run("revoked") {
                    try { entered.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
                } }
            }
            withTimeout(5000) { entered.await() }
            flights.cancel("revoked")
            assertTrue(reader.await().exceptionOrNull() is CancellationException)
            withTimeout(5000) { stopped.await() }
            flights.run("revoked") { approved = true }
            assertTrue(approved)
        } finally { scope.cancel() }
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
