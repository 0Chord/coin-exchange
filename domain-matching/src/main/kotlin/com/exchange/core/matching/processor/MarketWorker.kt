package com.exchange.core.matching.processor

import com.exchange.core.common.MarketId
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.event.MatchingEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 마켓당 한 스레드에서 매칭 엔진을 호출해 가격·시간 우선순위와 순번을 유지한다. */
internal class MarketWorker(
    private val marketId: MarketId,
    private val engine: MatchingEngine = MatchingEngine(),
) : AutoCloseable {
    private val executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "matching-worker-${marketId.value}").apply {
                isDaemon = true
            }
        }

    private val closed = AtomicBoolean(false)

    /** 마켓 중단을 유발한 최초 실패 원인을 후속 요청 거절에 사용한다. */
    private val failure = AtomicReference<Throwable?>(null)

    /**
     * 사전 작업, 매칭, 후속 처리까지 성공하면 future를 완료한다.
     * 사전 작업 자체가 실패하거나 사전 작업 없이 매칭이 실패하면 해당 명령만 실패한다.
     * 사전 작업 성공 뒤 매칭이 실패하거나 후속 처리가 실패하면 같은 마켓의 대기·신규 명령도 거절한다.
     * 중단 조건은 `beforeMatching != null || matchingCompleted`이며, 이미 반영한 예약·주문장·저장 결과는 남을 수 있다.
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

        if (closed.get()) {
            return CompletableFuture.failedFuture(RejectedExecutionException("market worker is closed"))
        }

        failure.get()?.let { cause ->
            return CompletableFuture.failedFuture(marketUnavailable(cause))
        }

        val future = CompletableFuture<List<MatchingEvent>>()

        try {
            executor.execute {
                // 대기 중에 앞선 명령이 마켓을 중단했을 수 있다.
                val previousFailure = failure.get()

                if (previousFailure != null) {
                    future.completeExceptionally(
                        marketUnavailable(previousFailure),
                    )
                    return@execute
                }

                try {
                    beforeMatching?.invoke()
                } catch (error: Throwable) {
                    future.completeExceptionally(error)
                    return@execute
                }

                var matchingCompleted = false

                try {
                    val events = engine.process(command)
                    matchingCompleted = true

                    eventHandler(events)
                    future.complete(events)
                } catch (error: Throwable) {
                    if (beforeMatching != null || matchingCompleted) {
                        failure.compareAndSet(null, error)
                    }

                    future.completeExceptionally(error)
                }
            }
        } catch (error: RejectedExecutionException) {
            future.completeExceptionally(error)
        }

        return future
    }

    private fun marketUnavailable(cause: Throwable): RejectedExecutionException =
        RejectedExecutionException(
            "market ${marketId.value} is unavailable after command processing failure",
            cause,
        )

    /** 접수를 닫고, 이미 큐에 들어간 작업의 종료를 기다리지 않고 반환한다. */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdown()
        }
    }
}
