package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import org.slf4j.Logger
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 완료 콜백이 끝날 때까지 슬롯을 점유한다. 보호 확인과 종료가 경합해도 최초 결과만 전달한다. */
internal class GatewayCompletions(
    private val settings: AeronGatewaySettings,
    private val logger: Logger,
) : AutoCloseable {
    private val shutdownFailure = AtomicReference<Throwable?>()
    private val completionContext = ThreadLocal<Boolean>()

    private val completionPermits = Semaphore(settings.queueCapacity + settings.maxInFlight)
    private val completions = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("bounded-http-completion-", 0).factory())
    val inCallback: Boolean get() = completionContext.get() == true
    val idle: Boolean get() = completionPermits.availablePermits() == settings.queueCapacity + settings.maxInFlight

    fun reserve(): Boolean = completionPermits.tryAcquire()

    fun release() = completionPermits.release()

    fun <T> complete(
        pending: PendingGatewayCall<T>,
        response: T?,
        error: Throwable?,
    ) {
        if (!pending.terminal.compareAndSet(false, true)) return
        try {
            completions.execute {
                completeFuture(pending, response, error)
            }
        } catch (_: RejectedExecutionException) {
            completeFuture(pending, response, error)
        }
    }

    private fun <T> completeFuture(
        pending: PendingGatewayCall<T>,
        response: T?,
        error: Throwable?,
    ) {
        completionContext.set(true)
        try {
            if (error != null) pending.result.completeExceptionally(error) else pending.result.complete(checkNotNull(response))
        } finally {
            completionContext.remove()
            completionPermits.release()
        }
    }

    /** 전송 소유자가 마지막 결과를 제출한 뒤 정리하며, 멈춘 콜백을 무한히 기다리지 않는다. */
    override fun close() {
        completions.shutdown()
        try {
            if (!completions.awaitTermination(settings.startupTimeoutMs + 1_000, TimeUnit.MILLISECONDS)) {
                val failure = IllegalStateException("Bounded Aeron 완료 callback의 종료 대기 시간이 초과됐습니다")
                shutdownFailure.compareAndSet(null, failure)
                completions.shutdownNow()
                completions.awaitTermination(250, TimeUnit.MILLISECONDS)
                logger.warn(failure.message)
            }
        } catch (error: InterruptedException) {
            shutdownFailure.compareAndSet(null, error)
            completions.shutdownNow()
            Thread.currentThread().interrupt()
            logger.warn("Bounded Aeron 완료 callback의 종료 대기가 중단됐습니다", error)
        }
    }

    fun checkClosed() {
        shutdownFailure.get()?.let { throw IllegalStateException("Bounded Aeron 완료 처리를 종료하지 못했습니다", it) }
    }
}
