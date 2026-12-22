package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class GatewayStartup {
    private val ready = CountDownLatch(1)
    private val failure = AtomicReference<Throwable?>()

    val pending: Boolean get() = ready.count > 0

    fun signal() = ready.countDown()

    fun recordFailure(error: Throwable) {
        failure.compareAndSet(null, error)
    }

    fun await(
        owner: AutoCloseable,
        timeoutMs: Long,
        timeoutMessage: String,
        failureMessage: String,
    ) {
        try {
            check(ready.await(timeoutMs + 1_000, TimeUnit.MILLISECONDS)) { timeoutMessage }
            failure.get()?.let { throw IllegalStateException(failureMessage, it) }
        } catch (error: Throwable) {
            try {
                owner.close()
            } catch (cleanup: Throwable) {
                if (error !== cleanup) error.addSuppressed(cleanup)
                if (cleanup is InterruptedException) Thread.currentThread().interrupt()
            }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }
}
