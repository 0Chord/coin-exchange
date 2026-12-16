package com.exchange.core.api.trading.infrastructure.aeron.gateway

import com.exchange.core.api.order.application.model.TradingAdmissionResult
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 완료 콜백이 게이트웨이를 닫을 때 자신의 종료를 다시 기다리지 않도록 실행 문맥을 구분한다. */
internal class AdmissionCompletions(
    private val settings: AeronGatewaySettings,
    private val metrics: GatewayMetrics,
) {
    private val logger = LoggerFactory.getLogger(AeronOrderGateway::class.java)
    private val shutdownFailure = AtomicReference<Throwable?>()
    private val completionPermits = Semaphore(settings.queueCapacity + settings.maxInFlight)
    private val completionContext = ThreadLocal<Boolean>()
    private val completionExecutor =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("aeron-order-completion-", 0).factory())

    fun isCompleting(): Boolean = completionContext.get() == true

    /** 실행 슬롯을 모두 쓴 경우에도 현재 스레드에서 콜백을 끝낸다. */
    fun complete(
        pending: PendingAdmission,
        result: TradingAdmissionResult,
    ) {
        if (!pending.recordResult(result)) return
        if (!completionPermits.tryAcquire()) {
            completeFuture(pending, result)
            return
        }
        try {
            completionExecutor.execute {
                try {
                    completeFuture(pending, result)
                } finally {
                    completionPermits.release()
                }
            }
        } catch (_: RejectedExecutionException) {
            completionPermits.release()
            completeFuture(pending, result)
        }
    }

    private fun completeFuture(
        pending: PendingAdmission,
        result: TradingAdmissionResult,
    ) {
        completionContext.set(true)
        try {
            pending.completeFuture(result)
        } finally {
            metrics.completionFinished()
            completionContext.remove()
        }
    }

    /** worker의 마지막 완료 제출 뒤 호출한다. daemon 작업 때문에 종료를 무한히 기다리지 않는다. */
    fun stop(): Boolean {
        completionExecutor.shutdown()
        try {
            if (!completionExecutor.awaitTermination(settings.startupTimeoutMs + 1_000, TimeUnit.MILLISECONDS)) {
                val failure = IllegalStateException("Aeron 주문 완료 callback의 종료 대기 시간이 초과됐습니다")
                shutdownFailure.compareAndSet(null, failure)
                completionExecutor.shutdownNow()
                completionExecutor.awaitTermination(250, TimeUnit.MILLISECONDS)
                logger.warn(failure.message)
            }
        } catch (error: InterruptedException) {
            shutdownFailure.compareAndSet(null, error)
            completionExecutor.shutdownNow()
            Thread.currentThread().interrupt()
            logger.warn("Aeron 주문 완료 callback의 종료 대기가 중단됐습니다", error)
        }
        return completionExecutor.isTerminated
    }

    fun checkShutdown() {
        shutdownFailure.get()?.let { throw IllegalStateException("Aeron HTTP gateway 완료 처리를 종료하지 못했습니다", it) }
    }
}
