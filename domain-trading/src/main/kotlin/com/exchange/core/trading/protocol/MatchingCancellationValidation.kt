package com.exchange.core.trading.protocol

import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.result.MatchingResultValidator
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext

internal object MatchingCancellationValidation {
    fun requireExpiration(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
    ) {
        require(
            result.resultSequence > result.input.dispatchSequence && result.reason == null &&
                result.eventCount == 1 && result.effects.size == 1,
        )
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, 1))
        MatchingResultValidator.validateCompleteEvents(
            MatchingInputValidation.expirationCommand(result.input),
            1,
            result.engineSequenceAfter,
            result.engineSequenceAfter,
            result.events,
        )
        val event = result.events.single() as? OrderCancelled ?: throw IllegalArgumentException("missing expiration event")
        val effect = result.effects.single()
        val remaining = requireNotNull(effect.beforeQuantity)
        require(
            effect.origin == result.input && effect.disposition == MatchingOrderDisposition.EXPIRED &&
                remaining.value > 0L && remaining == event.remainingQuantity &&
                remaining <= requireNotNull(result.input.order.quantity) && effect.afterQuantity == Quantity.ZERO,
        )
        require(context.accepts(result.input.context))
        result.input.context.market
            .requireOrderUnits(requireNotNull(result.input.order.price), remaining)
    }

    fun requireCancellation(
        manifest: TradingClusterManifest,
        context: TradingMarketContext,
        inputStream: FundsDispatchStream,
        result: MatchingResultEnvelope,
        inputContractVersion: Int,
    ) {
        require(result.reason == null && result.eventCount == 1)
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, 1))
        MatchingResultValidator.validateCompleteEvents(
            MatchingInputValidation.cancelCommand(result.input),
            1,
            result.engineSequenceAfter,
            result.engineSequenceAfter,
            result.events,
        )
        when (result.outcome) {
            MatchingOutcome.CANCELLED -> {
                val event = result.events.single() as? OrderCancelled ?: throw IllegalArgumentException("missing cancellation event")
                require(result.effects.size == 1)
                val effect = result.effects.single()
                MatchingInputValidation.requireValid(manifest, context, inputStream, effect.origin, inputContractVersion)
                MatchingInputValidation.requireCancellationOrigin(result.input, effect.origin)
                val before = requireNotNull(effect.beforeQuantity)
                val after = requireNotNull(effect.afterQuantity)
                require(before == event.remainingQuantity && before.value > 0)
                require(before <= requireNotNull(effect.origin.order.quantity) && after.isZero())
                require(effect.disposition == MatchingOrderDisposition.CANCELLED)
                effect.origin.context.market
                    .requireOrderUnits(requireNotNull(effect.origin.order.price), before)
            }

            MatchingOutcome.CANCEL_REJECTED -> {
                val event =
                    result.events.single() as? OrderCancelRejected ?: throw IllegalArgumentException("missing cancellation rejection")
                require(event.reason == "order not found") { "invalid cancellation rejection reason" }
                require(result.effects.isEmpty())
            }

            else -> {
                throw IllegalArgumentException("cancellation result contains submit outcome")
            }
        }
    }
}
