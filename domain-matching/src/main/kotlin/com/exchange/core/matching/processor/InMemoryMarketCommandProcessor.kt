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
    /**
     * marketId별 worker 저장소.
     *
     * 여러 thread가 동시에 submit할 수 있으므로 일반 HashMap이 아니라 ConcurrentHashMap을 쓴다.
     */
    private val workers = ConcurrentHashMap<MarketId, MarketWorker>()

    /** processor 종료가 시작되었는지 나타내는 thread-safe flag. */
    private val closed = AtomicBoolean(false)

    /**
     * command가 속한 마켓의 worker를 찾아 queue에 제출한다.
     *
     * 같은 marketId의 최초 요청만 [MarketWorker]를 생성하고 이후 요청은 기존 worker를
     * 공유한다. processor가 닫힌 뒤 들어온 요청은 실행하지 않고 실패한 future를 반환한다.
     *
     * @param command 처리할 새 주문 또는 취소 command
     * @param beforeMatching 매칭 전에 실행할 자금 예약 등의 작업
     * @param eventHandler matching 직후 같은 worker에서 실행할 후속 처리
     * @return worker가 완료시킬 event future
     */
    override fun submit(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)?,
        eventHandler: (List<MatchingEvent>) -> Unit,
    ): CompletableFuture<List<MatchingEvent>> {
        if (closed.get()) {
            return CompletableFuture.failedFuture(RejectedExecutionException("market command processor is closed"))
        }

        // market worker가 없으면 새로 만들고, 이미 있으면 기존 worker를 재사용한다.
        // computeIfAbsent를 쓰면 같은 market worker가 map에 하나만 남는다.
        val worker =
            workers.computeIfAbsent(command.marketId) { marketId ->
                MarketWorker(marketId)
            }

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

    /**
     * 새 명령을 거절하고 모든 마켓 worker의 종료를 시작한다.
     * 접수된 작업은 취소하지 않으며 종료 완료를 기다리지 않는다.
     *
     * [AtomicBoolean.compareAndSet]으로 최초 호출만 실제 shutdown을 수행하므로 여러 번
     * 호출해도 안전하다.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            workers.values.forEach { worker -> worker.close() }
        }
    }
}
