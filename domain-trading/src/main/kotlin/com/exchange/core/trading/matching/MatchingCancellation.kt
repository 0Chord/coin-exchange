package com.exchange.core.trading.matching

import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.MatchingIntakeReply
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.MatchingResultValidation
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultCharge
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class MatchingCancellation(
    private val writer: MatchingWriter,
) {
    private val configuration = writer.configuration

    /** 전체 결과의 단일건·누적 예산을 확인한 뒤에만 취소 후보와 prefix를 함께 반영한다. */
    fun apply(
        state: MatchingData,
        progress: MatchingProgress,
        input: FundsOrderDispatch,
        before: Long,
        resultSequence: Long,
        expiredAt: Long? = null,
    ): MatchingIntakeReply {
        val command =
            if (expiredAt == null) MatchingInputValidation.cancelCommand(input) else MatchingInputValidation.expirationCommand(input)
        val plan = state.engine.prepareCancel(command)
        val origin = state.active[input.stream.marketId to input.order.orderId]
        val event = plan.event
        check(event !is OrderCancelRejected || (expiredAt == null && event.reason == "order not found")) {
            "matching cancellation owner differs"
        }
        val disposition = if (expiredAt == null) MatchingOrderDisposition.CANCELLED else MatchingOrderDisposition.EXPIRED
        val effects =
            if (event is OrderCancelled) {
                listOf(
                    MatchingOrderEffect(checkNotNull(origin), event.remainingQuantity, Quantity.ZERO, disposition),
                )
            } else {
                check(origin == null) { "matching cancellation origin remains without an order" }
                emptyList()
            }
        val outcome =
            when {
                expiredAt != null -> MatchingOutcome.EXPIRED
                event is OrderCancelled -> MatchingOutcome.CANCELLED
                else -> MatchingOutcome.CANCEL_REJECTED
            }
        val result =
            MatchingResultEnvelope(
                configuration.resultStream(input.stream.marketId),
                resultSequence,
                input,
                outcome,
                null,
                before,
                plan.lastEngineSequence,
                plan.events,
                effects,
                expiredAtEpochMillis = expiredAt,
            )
        MatchingResultValidation.requireResult(configuration, result)
        val bytes = result.canonicalBytes
        if (!writer.canRetain(state, progress, result)) return MatchingIntakeReply(MatchingIntakeStatus.BUSY)
        val releasedBytes = if (effects.isEmpty()) 0L else MatchingResultCharge.active(checkNotNull(origin))
        val activeBytes = Math.subtractExact(state.activeBytes, releasedBytes)
        val localActiveBytes = Math.subtractExact(progress.activeBytes, releasedBytes)
        val resultBytes = Math.addExact(state.resultBytes, bytes)
        val localResultBytes = Math.addExact(progress.resultBytes, bytes)
        val resultEntries = Math.addExact(state.resultEntries, 1)
        writer.mutate {
            state.engine.apply(plan)
            if (effects.isNotEmpty()) {
                check(state.active.remove(input.stream.marketId to input.order.orderId) == origin)
                progress.forgetExpiration(checkNotNull(origin))
                progress.activeOrders--
                state.engine.releaseTerminalOrderIdentity(input.stream.marketId, input.order.orderId)
            }
            progress.retain(result)
            state.queryResults?.record(result)
            if (expiredAt == null) progress.appliedThrough = input.dispatchSequence
            progress.resultIssued = result.resultSequence
            progress.resultBytes = localResultBytes
            progress.activeBytes = localActiveBytes
            state.activeBytes = activeBytes
            state.resultBytes = resultBytes
            state.resultEntries = resultEntries
        }
        val ack =
            if (expiredAt == null) {
                FundsMatchingAppliedAck(input.stream, progress.appliedThrough, configuration.context(input.stream.marketId))
            } else {
                null
            }
        return MatchingIntakeReply(MatchingIntakeStatus.APPLIED, result, ack)
    }
}
