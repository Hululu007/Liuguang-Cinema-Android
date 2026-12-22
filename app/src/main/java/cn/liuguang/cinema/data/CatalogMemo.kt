package cn.liuguang.cinema.data

import kotlinx.coroutines.*

/**
 * Read-only single-flight for remote search and detail. The last waiter owns
 * cancellation. Entries are small, short-lived, never persisted, never shared
 * between a paired caller and the local UI.
 */
internal class CatalogMemo(private val now: () -> Long = { System.nanoTime()/1_000_000L }) {
    data class Key(val site: String,val generation: Long,val request: CatalogRequest,val account: Long = 0, val card: Film? = null, val shared: Boolean = false)
    private data class Hit(val page: CatalogPage,val until: Long,val weight: Int)
    private data class Measured(val page: CatalogPage, val cost: Int)
    private class Flight(val reload: Boolean, val work: Deferred<Measured>,var users: Int = 0, var changed: Boolean = false)
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = HashMap<Key,Flight>()
    private val ready = LinkedHashMap<Key,Hit>(64,.75f,true)
    private var weight = 0

    @Synchronized fun invalidate() {
        // Do not cancel an unrelated active category refresh when a live source changes.
        // A detached completion cannot publish into the new generation.
        ready.clear()
        running.clear()
        weight = 0
    }

    /** A setting may have committed even if its receipt never made it back.
     * Detach both audiences and reject late reads from that component only. */
    @Synchronized fun settingsChanged(sites: Set<String>) {
        val stored = ready.entries.iterator()
        while (stored.hasNext()) {
            val row = stored.next()
            if (row.key.site in sites) {
                weight -= row.value.weight
                stored.remove()
            }
        }
        val active = running.entries.iterator()
        while (active.hasNext()) {
            val row = active.next()
            if (row.key.site in sites) {
                row.value.changed = true
                active.remove()
            }
        }
    }

    /** Take only references to fresh catalog pages. This view neither extends their
     * lifetime nor changes LRU order. Never expose a detail, search, or pending fetch. */
    @Synchronized fun visiblePages(generation: Long, accounts: Map<String,Long>): List<List<Film>> {
        val stamp = now()
        return ready.entries.mapNotNull { (key,hit) ->
            if (key.shared || key.request.op != "home" && key.request.op != "category" ||
                key.generation != generation || accounts[key.site] != key.account ||
                stamp >= hit.until || hit.page.films.isEmpty()) null else hit.page.films
        }.asReversed()
    }

    private fun estimate(page: CatalogPage): Int {
        if (page.films.isEmpty() && page.categories.isEmpty() || page.films.size > 240 || page.categories.size > 200) return 0
        var cost = page.categories.sumOf { 70 + it.id.length + it.name.length } + (page.filters?.toString()?.length ?: 0)
        if (cost > 1_500_000) return 0
        for (f in page.films) {
            cost += 350 + f.id.length + f.name.length + f.actor.length + f.director.length + f.description.length +
                f.picture.length + f.wide.length + f.lyrics.length + f.webPage.length + f.remark.length + f.sidecar.length
            cost += (f.catalogAction?.payload?.length ?: 0) + (f.directoryIcon?.bytes?.size ?: 0)
            for (line in f.lines) for (ep in line.episodes) {
                cost += 70 + ep.name.length + ep.url.length
                if (cost > 1_500_000) return 0
            }
            if (cost > 1_500_000) return 0
        }
        return cost
    }

    suspend fun read(key: Key,reload: Boolean = false,fetch: suspend () -> CatalogPage): CatalogPage {
        currentCoroutineContext().ensureActive()
        val flight = synchronized(this) {
            val hit = ready[key]
            if (hit != null) {
                if (!reload && now() < hit.until) return hit.page
                ready.remove(key)
                weight -= hit.weight
            }
            // An explicit refresh supersedes a stale prefetch. Its original callers may
            // still finish, but only the newest request can publish into this cache.
            val prior = running[key]?.takeUnless { reload && !it.reload }
            val next = prior ?: Flight(reload, workers.async(start = CoroutineStart.LAZY) {
                val fetched = fetch()
                ensureActive()
                val page = if (key.request.op == "home" || key.request.op == "category") fetched
                    else fetched.copy(filters = null,categories = emptyList())
                // Traverse a large episode list only once, and never on a UI waiter.
                Measured(page, estimate(page))
            }).also { running[key] = it }
            next.also { it.users++ }
        }
        try {
            val (result,cost) = flight.work.await()
            currentCoroutineContext().ensureActive()
            val ttl = if (key.request.op in setOf("home", "category", "detail")) 120_000L else 35_000L
            synchronized(this) {
                if (flight.changed) throw UserProblem("站点设置已更新，请刷新页面")
                val cacheable = !(key.request.op == "search" && result.films.isEmpty())
                if (cacheable && cost > 0 && running[key] === flight && !ready.containsKey(key)) {
                    ready[key] = Hit(result,now()+ttl,cost)
                    weight += cost
                    while (weight > 8_000_000 || ready.size > 128) {
                        val iterator = ready.entries.iterator()
                        weight -= iterator.next().value.weight
                        iterator.remove()
                    }
                }
            }
            return result
        } finally {
            val last = synchronized(this) {
                val done = --flight.users == 0
                if (done && running[key] === flight) running.remove(key)
                done
            }
            if (last) flight.work.cancel()
        }
    }
}
