package com.exchange.core.matching.processor

import com.exchange.core.common.MarketId
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.event.MatchingEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 마켓당 한 스레드에서 매칭 엔진을 호출해 가격·시간 우선순위와 순번을 유지한다. */
internal class MarketWorker(
    private val marketId: MarketId,
    private val engine: MatchingEngine = MatchingEngine(),
) : AutoCloseable {
    private val executor =
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(),
            ThreadFactory { task ->
                Thread(task, "matching-worker-${marketId.value}").apply { isDaemon = true }
            },
        )

    /** 마켓 중단을 유발한 최초 실패 원인을 후속 요청 거절에 사용한다. */
    private val failure = AtomicReference<Throwable?>(null)

    private val completedCount = AtomicLong()
    private val failedCount = AtomicLong()
    private val rejectedCount = AtomicLong()

    fun metrics(): MarketWorkerMetrics =
        MarketWorkerMetrics(
            status = status(),
            queueDepth = executor.queue.size,
            queueCapacity = null,
            completedCount = completedCount.get(),
            failedCount = failedCount.get(),
            rejectedCount = rejectedCount.get(),
        )

    private fun status(): MarketWorkerStatus =
        when {
            executor.isTerminated -> MarketWorkerStatus.TERMINATED
            executor.isShutdown -> MarketWorkerStatus.DRAINING
            failure.get() != null -> MarketWorkerStatus.HALTED
            else -> MarketWorkerStatus.RUNNING
        }

    /**
     * 사전 작업, 매칭, 후속 처리까지 성공하면 future를 완료한다.
     * 사전 작업 자체가 실패하거나 사전 작업 없이 매칭이 실패하면 해당 명령만 실패한다.
     * 사전 작업 성공 뒤 매칭이 실패하거나 후속 처리가 실패하면 같은 마켓의 대기·신규 명령도 거절한다.
     * 중단 전에 반영된 예약, 주문장 변경과 저장 결과는 남을 수 있다.
     *
     * @throws IllegalArgumentException 명령의 마켓이 worker와 다른 경우
     */
    fun submit(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)?,
        eventHandler: (List<MatchingEvent>) -> Unit,
    ): CompletableFuture<List<MatchingEvent>> {
        require(command.marketId == marketId) {
            "command marketId must match worker marketId"
        }

        if (executor.isShutdown) {
            return reject(RejectedExecutionException("market worker is closed"))
        }

        failure.get()?.let { cause ->
            return reject(marketUnavailable(cause))
        }

        val future = CompletableFuture<List<MatchingEvent>>()
        try {
            executor.execute { processQueuedCommand(command, beforeMatching, eventHandler, future) }
        } catch (error: RejectedExecutionException) {
            return reject(error)
        }
        return future
    }

    fun reject(reason: RejectedExecutionException): CompletableFuture<List<MatchingEvent>> {
        rejectedCount.incrementAndGet()
        return CompletableFuture.failedFuture(reason)
    }

    private fun processQueuedCommand(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)?,
        eventHandler: (List<MatchingEvent>) -> Unit,
        future: CompletableFuture<List<MatchingEvent>>,
    ) {
        failure.get()?.let { cause ->
            rejectedCount.incrementAndGet()
            future.completeExceptionally(marketUnavailable(cause))
            return
        }

        var stage = MarketCommandStage.PREPARING
        val events: List<MatchingEvent>
        try {
            stage =
                if (beforeMatching == null) {
                    MarketCommandStage.MATCHING_WITHOUT_PREPARATION
                } else {
                    beforeMatching()
                    MarketCommandStage.MATCHING_AFTER_PREPARATION
                }
            events = engine.process(command)
            stage = MarketCommandStage.HANDLING_EVENTS
            eventHandler(events)
        } catch (error: Throwable) {
            if (stage.haltMarketOnFailure) failure.compareAndSet(null, error)
            failedCount.incrementAndGet()
            future.completeExceptionally(error)
            return
        }
        completedCount.incrementAndGet()
        future.complete(events)
    }

    private fun marketUnavailable(cause: Throwable): RejectedExecutionException =
        RejectedExecutionException(
            "market ${marketId.value} is unavailable after command processing failure",
            cause,
        )

    /** 접수를 닫고, 이미 큐에 들어간 작업의 종료를 기다리지 않고 반환한다. */
    override fun close() {
        executor.shutdown()
    }

    fun awaitTermination(timeoutNanos: Long): Boolean = executor.awaitTermination(timeoutNanos, TimeUnit.NANOSECONDS)
}
