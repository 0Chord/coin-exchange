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
            } catch (observerFailure: Error) {
                val businessFailure = failure
                if (businessFailure == null) throw observerFailure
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
