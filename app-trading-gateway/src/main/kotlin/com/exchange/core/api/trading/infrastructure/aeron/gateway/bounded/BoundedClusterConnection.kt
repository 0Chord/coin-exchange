package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import io.aeron.cluster.client.AeronCluster
import io.aeron.exceptions.TimeoutException
import java.util.concurrent.TimeUnit

/**
 * 금융 요청이 생기기 전에 탐색을 재시도한다. 오래된 leader 리다이렉트는 짧게 시도한 뒤
 * 포기하지만, 이미 연결된 세션은 설정한 timeout을 유지한다.
 * Aeron 1.53.3의 AsyncConnect.close는 미완료 시도를 정리하며, DONE 이후에는 아무 작업도 하지 않는다.
 */
internal fun connectInitialBoundedCluster(
    startupTimeoutNs: Long,
    contextFactory: () -> AeronCluster.Context,
    failure: () -> Throwable? = { null },
    nanoTime: () -> Long = System::nanoTime,
    open: (AeronCluster.Context) -> AeronCluster.AsyncConnect = AeronCluster::asyncConnect,
    idle: () -> Unit = TradingAeronRuntime.idleStrategy()::idle,
): AeronCluster {
    require(startupTimeoutNs > 0)
    val deadline = nanoTime() + startupTimeoutNs
    var lastTimeout: TimeoutException? = null
    while (true) {
        failure()?.let { throw it }
        check(!Thread.currentThread().isInterrupted) { "initial bounded cluster discovery interrupted" }
        val remaining = deadline - nanoTime()
        if (remaining <= 0) throw lastTimeout ?: TimeoutException("initial bounded cluster discovery deadline exceeded")
        val context = contextFactory()
        var attempt: AeronCluster.AsyncConnect? = null
        var connected: AeronCluster? = null
        var primaryFailure: Throwable? = null
        try {
            attempt = open(context)
            val attemptDeadline = nanoTime() + minOf(TimeUnit.SECONDS.toNanos(2), maxOf(0L, deadline - nanoTime()))
            while (nanoTime() - deadline < 0 && nanoTime() - attemptDeadline < 0) {
                failure()?.let { throw it }
                check(!Thread.currentThread().isInterrupted) { "initial bounded cluster discovery interrupted" }
                connected = attempt.poll()
                if (connected != null) {
                    if (nanoTime() - deadline >= 0) {
                        connected.close()
                        connected = null
                        throw TimeoutException("initial bounded cluster discovery deadline exceeded")
                    }
                    return connected
                }
                idle()
            }
            throw TimeoutException("initial bounded cluster discovery attempt timed out: ${attempt.state()}")
        } catch (error: Throwable) {
            primaryFailure = error
            if (error !is TimeoutException) throw error
            lastTimeout = error
        } finally {
            try {
                if (attempt == null) context.close() else attempt.close()
            } catch (cleanup: Throwable) {
                val original = primaryFailure
                if (original != null) {
                    if (cleanup !== original) original.addSuppressed(cleanup)
                    throw original
                }
                try {
                    connected?.close()
                } catch (closingClient: Throwable) {
                    if (closingClient !==
                        cleanup
                    ) {
                        cleanup.addSuppressed(closingClient)
                    }
                }
                throw cleanup
            }
        }
    }
}
