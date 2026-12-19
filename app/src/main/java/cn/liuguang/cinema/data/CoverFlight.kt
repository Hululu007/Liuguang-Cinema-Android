package cn.liuguang.cinema.data

import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

/** Share only the network/cache fill. Each follower keeps its own target, size,
 * lifecycle and transformations. Never use the first composable's context for a second. */
internal class CoverFlight : Interceptor {
    private sealed interface Outcome {
        data object Filled : Outcome
        data object Abandoned : Outcome
        class Failed(val error: Throwable) : Outcome
    }
    private val pending = ConcurrentHashMap<String,CompletableDeferred<Outcome>>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val key = request.diskCacheKey
        if (key == null || !key.startsWith(PREFIX) || !request.diskCachePolicy.readEnabled ||
            !request.diskCachePolicy.writeEnabled) return chain.proceed()

        val mine = CompletableDeferred<Outcome>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val other = pending.putIfAbsent(key,mine) ?: break
            when (val outcome = other.await()) {
                Outcome.Abandoned -> continue // Only one remaining caller takes over.
                Outcome.Filled -> return chain.proceed()
                is Outcome.Failed -> return ErrorResult(null,request,outcome.error)
            }
        }
        var outcome: Outcome = Outcome.Abandoned
        try {
            val result = chain.proceed()
            currentCoroutineContext().ensureActive()
            outcome = when (result) {
                is SuccessResult -> Outcome.Filled
                is ErrorResult -> if (result.throwable is CancellationException)
                    Outcome.Abandoned else Outcome.Failed(result.throwable)
            }
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            outcome = Outcome.Failed(e)
            throw e
        } finally {
            pending.remove(key,mine)
            mine.complete(outcome)
        }
    }
    companion object { const val PREFIX = "art-v2:" }
}
