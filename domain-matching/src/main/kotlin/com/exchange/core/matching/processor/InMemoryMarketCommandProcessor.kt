package com.exchange.core.matching.processor

import com.exchange.core.common.MarketId
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.event.MatchingEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JVM 메모리에서 마켓별 단일 스레드 worker를 관리한다.
 *
 * 실행 방식·용량·종료의 현재 한계는 저장소 `engineering/flow-and-scope-contract.md`의
 * ‘실행기의 종료와 현재 한계’에서 설명한다.
 */
class InMemoryMarketCommandProcessor : MarketCommandProcessor {
    /** 동시에 첫 요청이 들어와도 마켓마다 worker 하나를 공유한다. */
    private val workers = ConcurrentHashMap<MarketId, MarketWorker>()

    private val closed = AtomicBoolean(false)

    /** 닫힌 실행기에 제출하면 실패한 future를 반환한다. */
    override fun submit(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)?,
        eventHandler: (List<MatchingEvent>) -> Unit,
    ): CompletableFuture<List<MatchingEvent>> {
        if (closed.get()) {
            return CompletableFuture.failedFuture(RejectedExecutionException("market command processor is closed"))
        }

        val worker =
            workers.computeIfAbsent(command.marketId) { marketId ->
                MarketWorker(marketId)
            }

        // worker를 얻는 동안 종료가 시작됐다면 이 worker도 닫는다.
        if (closed.get()) {
            worker.close()
            return CompletableFuture.failedFuture(RejectedExecutionException("market command processor is closed"))
        }

        return worker.submit(
            command = command,
            beforeMatching = beforeMatching,
            eventHandler = eventHandler,
        )
    }

    /** 새 접수를 닫고, 대기 작업은 실행에 맡긴 채 종료 완료를 기다리지 않고 반환한다. */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            workers.values.forEach { worker -> worker.close() }
        }
    }
}
