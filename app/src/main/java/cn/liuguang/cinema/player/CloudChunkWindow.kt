package cn.liuguang.cinema.player

import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reserve a complete, ordered window. Cancellation makes Future.get exit before the
 * socket worker has necessarily stopped touching its array. Retain the reservation
 * until the owner and every submitted worker have actually left.
 */
internal class CloudChunkWindow private constructor(
    private val budget: Semaphore,
    private val bytes: Int
) : Closeable {
    private val users = AtomicInteger(1)

    fun submit(pool: ThreadPoolExecutor,read: () -> Unit): FutureTask<Unit> {
        val task = object : FutureTask<Unit>(Callable { read() }) {
            override fun run() {
                try { super.run() } finally { release() }
            }
        }
        users.incrementAndGet()
        try {
            // Use execute so that even an already-cancelled queued task runs its finally.
            pool.execute(task)
        } catch (e: RuntimeException) {
            release()
            throw e
        }
        return task
    }

    private fun release() {
        if (users.decrementAndGet() == 0) budget.release(bytes)
    }

    override fun close() = release()

    companion object {
        fun reserve(budget: Semaphore,bytes: Int): CloudChunkWindow? =
            if (budget.tryAcquire(bytes)) CloudChunkWindow(budget,bytes) else null
    }
}
