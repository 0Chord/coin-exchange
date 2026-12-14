package com.exchange.core.trading.matching

import com.exchange.core.matching.engine.BoundedSubmitPreparation
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.MatchingIntakeReply
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.MatchingResultValidation
import com.exchange.core.trading.protocol.ValidatedDispatch
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultCharge
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class MatchingSubmission(
    private val writer: MatchingWriter,
) {
    private val configuration = writer.configuration

    fun apply(
        state: MatchingData,
        progress: MatchingProgress,
        validated: ValidatedDispatch,
        matchingTime: Long,
        before: Long,
        resultSequence: Long,
    ): MatchingIntakeReply {
        val input = validated.input
        val deadline = input.order.expiresAtEpochMillis
        val expiredAt = matchingTime.takeIf { deadline != null && deadline <= it }
        val candidateEvents = minOf(configuration.limits.maxResultEvents.toLong(), configuration.limits.maxSingleResultBytes / 32).toInt()
        val prepared =
            if (expiredAt == null) {
                state.engine.prepareSubmitBounded(MatchingInputValidation.command(input), candidateEvents)
            } else {
                null
            }
        if (prepared is BoundedSubmitPreparation.SequenceExhausted) return MatchingIntakeReply(MatchingIntakeStatus.SEQUENCE_EXHAUSTED)
        var plan = (prepared as? BoundedSubmitPreparation.Prepared)?.plan
        var result =
            when {
                expiredAt != null -> rejected(input, before, resultSequence, MatchingNotExecutedReason.EXPIRED, expiredAt)
                plan == null -> rejected(input, before, resultSequence, MatchingNotExecutedReason.RESULT_TOO_LARGE)
                else -> matched(state, input, plan, before, resultSequence)
            }
        if (configuration.exceedsResultBudget(result)) {
            check(expiredAt == null) { "matching result budget cannot retain an expired admission" }
            result = rejected(input, before, resultSequence, MatchingNotExecutedReason.RESULT_TOO_LARGE)
            plan = null
        }
        var removedCount = 0
        var removedBytes = 0L
        for (index in 1 until result.effects.size) {
            val effect = result.effects[index]
            if (effect.disposition == MatchingOrderDisposition.TERMINAL) {
                removedCount++
                removedBytes = Math.addExact(removedBytes, MatchingResultCharge.active(effect.origin))
            }
        }
        var add = result.outcome == MatchingOutcome.MATCHED && result.effects.first().disposition == MatchingOrderDisposition.RESTING
        val addedBytes = if (add) MatchingResultCharge.active(input) else 0L
        val countDelta = (if (add) 1 else 0) - removedCount
        val newActiveBytes = Math.addExact(Math.subtractExact(state.activeBytes, removedBytes), addedBytes)
        val newLocalBytes = Math.addExact(Math.subtractExact(progress.activeBytes, removedBytes), addedBytes)
        val local = configuration.limits.marketLimits.getValue(input.stream.marketId)
        if (state.active.size.toLong() + countDelta > configuration.limits.maxActiveOrders ||
            progress.activeOrders.toLong() + countDelta > local.maxActiveOrders ||
            newActiveBytes > configuration.limits.maxActiveBytes || newLocalBytes > local.maxActiveBytes
        ) {
            result = rejected(input, before, resultSequence, MatchingNotExecutedReason.ACTIVE_ORDER_LIMIT)
            plan = null
            add = false
        }
        val bytes = result.canonicalBytes
        if (!writer.canRetain(state, progress, result)) return MatchingIntakeReply(MatchingIntakeStatus.BUSY)
        MatchingResultValidation.requirePrepared(validated, result)
        val newResultBytes = Math.addExact(state.resultBytes, bytes)
        val newLocalResultBytes = Math.addExact(progress.resultBytes, bytes)
        val newResultCount = Math.addExact(state.resultEntries, 1)
        writer.mutate {
            if (plan != null) {
                state.engine.apply(plan)
                for (index in 1 until result.effects.size) {
                    val effect = result.effects[index]
                    if (effect.disposition != MatchingOrderDisposition.TERMINAL) continue
                    check(state.active.remove(input.stream.marketId to effect.orderId) == effect.origin)
                    progress.forgetExpiration(effect.origin)
                }
                if (add) {
                    check(state.active.put(input.stream.marketId to input.order.orderId, input) == null)
                    progress.trackExpiration(input)
                }
            }
            progress.retain(result)
            state.queryResults?.record(result)
            progress.appliedThrough = input.dispatchSequence
            progress.lastSourceAdmissionSequence = input.admissionSequence
            progress.lastSourceMarketAdmissionSequence = input.marketAdmissionSequence
            progress.resultIssued = result.resultSequence
            progress.resultBytes = newLocalResultBytes
            if (plan != null) {
                progress.activeOrders += countDelta
                progress.activeBytes = newLocalBytes
                state.activeBytes = newActiveBytes
            }
            state.resultBytes = newResultBytes
            state.resultEntries = newResultCount
            for (effect in result.effects) {
                if (effect.disposition == MatchingOrderDisposition.TERMINAL ||
                    effect.disposition == MatchingOrderDisposition.MARKET_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.IOC_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.FOK_TERMINATED
                ) {
                    state.engine.releaseTerminalOrderIdentity(input.stream.marketId, effect.orderId)
                }
            }
        }
        val ack = FundsMatchingAppliedAck(input.stream, progress.appliedThrough, configuration.context(input.stream.marketId))
        return MatchingIntakeReply(MatchingIntakeStatus.APPLIED, result, ack)
    }

    private fun matched(
        state: MatchingData,
        input: FundsOrderDispatch,
        plan: SubmitOrderPlan,
        before: Long,
        resultSequence: Long,
    ): MatchingResultEnvelope =
        MatchingResultEnvelope(
            configuration.resultStream(input.stream.marketId),
            resultSequence,
            input,
            MatchingOutcome.MATCHED,
            null,
            before,
            plan.lastEngineSequence,
            plan.events,
            effects(input, plan) { orderId -> state.active[input.stream.marketId to orderId] },
        )

    private fun rejected(
        input: FundsOrderDispatch,
        before: Long,
        resultSequence: Long,
        reason: MatchingNotExecutedReason,
        expiredAt: Long? = null,
    ): MatchingResultEnvelope =
        MatchingResultEnvelope(
            configuration.resultStream(input.stream.marketId),
            resultSequence,
            input,
            MatchingOutcome.NOT_EXECUTED,
            reason,
            before,
            before,
            emptyList(),
            listOf(MatchingOrderEffect(input, input.order.quantity, input.order.quantity, MatchingOrderDisposition.NOT_EXECUTED)),
            expiredAtEpochMillis = expiredAt,
        )
}
