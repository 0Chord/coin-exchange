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

/**
 * 하나의 market을 담당하는 worker.
 *
 * 이 worker 안의 MatchingEngine은 이 worker의 single thread executor에서만 호출된다.
 * 그래서 MatchingEngine 자체를 synchronized/lock 기반으로 만들지 않고도
 * 같은 market 안의 price-time priority와 sequence 순서를 지킬 수 있다.
 */
internal class MarketWorker(
    /** 이 worker가 전담하는 마켓. 다른 마켓 command는 받을 수 없다. */
    private val marketId: MarketId,
    /** 이 worker thread에서만 접근하는 해당 마켓의 mutable matching state. */
    private val engine: MatchingEngine = MatchingEngine(),
) : AutoCloseable {
    /**
     * market command를 하나씩 실행하는 executor.
     *
     * 작업은 여러 개 들어올 수 있지만 실행 thread는 하나다.
     * 따라서 같은 market의 command는 동시에 실행되지 않고 queue 순서대로 처리된다.
     */
    private val executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "matching-worker-${marketId.value}").apply {
                isDaemon = true
            }
        }

    /** executor 종료 여부를 여러 submit thread가 안전하게 확인하기 위한 flag. */
    private val closed = AtomicBoolean(false)

    /**
     * [submit]의 실패 분기에 따라 마켓 중단을 유발한 최초 원인.
     *
     * 예약만 남거나 엔진 상태와 저장된 event가 달라질 수 있으므로,
     * 이 값을 설정한 뒤에는 같은 마켓의 후속 command를 모두 실패시킨다.
     */
    private val failure = AtomicReference<Throwable?>(null)

    /**
     * command를 이 마켓의 단일 thread queue에 넣는다.
     *
     * [beforeMatching] → 엔진 → [eventHandler] 순서로 실행하고 모두 성공해야 완료된다.
     * 사전 작업 실패는 이 명령만 실패시킨다. 사전 작업 정상 반환 뒤 엔진이 실패하거나
     * eventHandler가 실패하면 같은 마켓의 대기·신규 명령을 최초 원인과 함께 거절한다.
     * 이때 중단 조건은 실제 부작용이 아닌 `beforeMatching != null || matchingCompleted`다.
     * 사전 작업 없는 엔진 실패는 이 명령만 실패시키며 상태 복구를 보장하지 않는다.
     * 마켓 중단도 이미 반영한 예약·엔진 상태·저장 결과를 되돌리지 않는다.
     *
     * @param command 이 worker의 [marketId]와 일치해야 하는 입력
     * @param beforeMatching 엔진 실행 전에 완료해야 할 함수. null이면 바로 엔진을 실행한다.
     * @param eventHandler 엔진 상태 변경 직후 실행할 event 저장 또는 발행 함수
     * @return 처리 결과 또는 실패 원인을 전달하는 future
     * @throws IllegalArgumentException command의 market이 worker market과 다른 경우
     */
    fun submit(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)?,
        eventHandler: (List<MatchingEvent>) -> Unit,
    ): CompletableFuture<List<MatchingEvent>> {
        // worker가 담당하는 market과 command market이 다르면 processor 구현 버그다.
        require(command.marketId == marketId) {
            "command marketId must match worker marketId"
        }

        if (closed.get()) {
            return CompletableFuture.failedFuture(RejectedExecutionException("market worker is closed"))
        }

        // 앞선 처리 실패로 중단한 마켓에서는 복구 전까지 새 작업을 실행하지 않는다.
        failure.get()?.let { cause ->
            return CompletableFuture.failedFuture(marketUnavailable(cause))
        }

        // submit을 호출한 thread는 matching을 직접 수행하지 않는다.
        // 결과를 담을 future만 만들고, 실제 처리는 executor에 맡긴다.
        val future = CompletableFuture<List<MatchingEvent>>()

        try {
            executor.execute {
                val previousFailure = failure.get()

                if (previousFailure != null) {
                    future.completeExceptionally(
                        marketUnavailable(previousFailure),
                    )
                    return@execute
                }

                try {
                    // 사전 작업이 실패하면 엔진을 실행하지 않고 이 요청만 실패시킨다.
                    beforeMatching?.invoke()
                } catch (error: Throwable) {
                    future.completeExceptionally(error)
                    return@execute
                }

                // 엔진이 정상 반환했는지 구분하여 후속 작업 실패 시 마켓을 중단한다.
                var matchingCompleted = false

                try {
                    val events = engine.process(command)
                    matchingCompleted = true

                    eventHandler(events)
                    future.complete(events)
                } catch (error: Throwable) {
                    // 성공한 사전 작업이나 엔진 변경이 남을 수 있으면 다음 명령을 받지 않는다.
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

    /**
     * 앞선 처리 실패 때문에 마켓 처리를 계속할 수 없음을 나타내는 예외를 만든다.
     *
     * @param cause 마켓 중단을 유발한 최초 실패 원인
     * @return 후속 command future에 전달할 거절 예외
     */
    private fun marketUnavailable(cause: Throwable): RejectedExecutionException =
        RejectedExecutionException(
            "market ${marketId.value} is unavailable after command processing failure",
            cause,
        )

    /**
     * 이 마켓의 executor가 새 작업을 받지 않도록 정상 shutdown을 시작한다.
     *
     * 이미 queue에 들어간 작업은 JVM ExecutorService의 shutdown 규칙에 따라 계속 실행된다.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdown()
        }
    }
}
