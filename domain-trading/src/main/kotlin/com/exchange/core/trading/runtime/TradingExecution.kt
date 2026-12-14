package com.exchange.core.trading.runtime

import com.exchange.core.trading.request.execution.TradingExecutionPhase
import com.exchange.core.trading.request.execution.TradingWriteGuard
import com.exchange.core.trading.settlement.OrderSettlementCalculator

internal class TradingExecution(
    val settlementCalculator: OrderSettlementCalculator,
) {
    private val writes = TradingWriteGuard()
    val isBlocked: Boolean get() = writes.isBlocked

    fun block() = writes.block()

    inline fun <T> observedExecutionPhase(
        admissionSequence: Long,
        phase: TradingExecutionPhase,
        observer: TradingExecutionObserver,
        action: () -> T,
    ): T {
        if (observer === TradingExecutionObserver.NONE) return action()
        try {
            observer.onPhaseStarted(admissionSequence, phase)
        } catch (_: Exception) {
            // 관측 실패는 금융 상태를 변경하거나 정상 실행을 차단하지 않는다.
        }
        var failure: Throwable? = null
        try {
            return action()
        } catch (businessFailure: Throwable) {
            failure = businessFailure
            throw businessFailure
        } finally {
            try {
                observer.onPhaseCompleted(admissionSequence, phase, failure)
            } catch (_: Exception) {
                // 원래의 업무 실패 또는 성공을 그대로 유지한다.
            } catch (observerFailure: Error) {
                // VM 오류는 숨기지 않는다. 업무 실패가 있으면 원본을 유지하며 함께 전달한다.
                val businessFailure = failure
                if (businessFailure == null) throw observerFailure
                // 검증 실패가 분류되어 있어도 치명적인 observer 오류를 복구 가능한 격리 상태로 바꾸어서는 안 된다.
                block()
                if (observerFailure !== businessFailure) businessFailure.addSuppressed(observerFailure)
            }
        }
    }

    inline fun <T> boundedMutation(crossinline action: () -> T): T = writes.mutate(action)

    inline fun <T, R> applyAndComplete(
        admissionSequence: Long,
        observer: TradingExecutionObserver,
        crossinline apply: () -> T,
        crossinline complete: (T) -> R,
    ): R {
        val applied =
            observedExecutionPhase(admissionSequence, TradingExecutionPhase.APPLY, observer) {
                writes.begin()
                apply()
            }
        return observedExecutionPhase(admissionSequence, TradingExecutionPhase.COMPLETION, observer) {
            writes.checkActive()
            val result = complete(applied)
            writes.complete()
            result
        }
    }
}
