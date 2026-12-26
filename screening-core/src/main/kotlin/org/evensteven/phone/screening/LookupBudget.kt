package org.evensteven.phone.screening

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One time limit shared by all lookups for one caller. Contacts and history belong
 * to other processes and can hang, and the caller waits on the main thread.
 */
class LookupBudget(
    budgetMs: Long = ScreeningEvaluator.DEFAULT_BUDGET_MS,
    private val executor: ExecutorService = sharedExecutor,
) {
    private val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)

    /** The result of [lookup], or [fallback] when it fails or the time is up. */
    fun <T> within(fallback: T, lookup: () -> T): T {
        val remainingNs = deadlineNs - System.nanoTime()
        if (remainingNs <= 0) return fallback
        val result = executor.submit(Callable { lookup() })
        return try {
            result.get(remainingNs, TimeUnit.NANOSECONDS)
        } catch (_: Exception) {
            result.cancel(true)
            fallback
        }
    }

    private companion object {
        val sharedExecutor: ExecutorService = Executors.newCachedThreadPool { task ->
            Thread(task, "screening-lookup").apply { isDaemon = true }
        }
    }
}
