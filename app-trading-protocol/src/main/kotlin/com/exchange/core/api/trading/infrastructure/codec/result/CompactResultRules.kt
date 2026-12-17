package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketTerminationReason
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_BATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_COMPACT_BATCH_ENTRIES
import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal object CompactResultRules {
    /** 생략할 체결·종료 필드를 원문과 똑같이 복원할 수 있을 때만 체결 전 maker 수량을 돌려준다. */
    fun compactMakerQuantity(
        result: MatchingResultEnvelope,
        market: Boolean,
        eventCount: Int,
    ): Long? {
        if (result.outcome != MatchingOutcome.MATCHED || result.reason != null || result.effects.size != 2 ||
            result.eventCount != eventCount ||
            result.engineSequenceAfter != result.engineSequenceBefore + eventCount
        ) {
            return null
        }
        val trade = result.events[0] as? TradeExecuted ?: return null
        val maker = result.effects[1]
        val makerPrice = maker.origin.order.price ?: return null
        val before = maker.beforeQuantity?.value ?: return null
        val after = maker.afterQuantity?.value ?: return null
        val taker = result.effects[0]
        if (taker.origin != result.input || taker.beforeQuantity != result.input.order.quantity) return null
        if (!matchesMaker(result, trade.quantity, before, after)) return null
        if (!matchesTrade(result, trade, makerPrice)) return null

        val complete =
            if (market) {
                matchesMarketTermination(result, trade.quantity, makerPrice, before, after)
            } else {
                matchesLimitCompletion(result, trade.quantity, makerPrice)
            }
        return if (complete) before else null
    }

    private fun matchesMaker(
        result: MatchingResultEnvelope,
        quantity: Quantity,
        before: Long,
        after: Long,
    ): Boolean {
        val maker = result.effects[1]
        val order = maker.origin.order
        val initial = order.quantity?.value ?: return false
        if (before !in quantity.value..initial || quantity.value == 0L || after != before - quantity.value) return false
        return maker.disposition == makerDisposition(after) &&
            maker.origin.dispatchSequence < result.input.dispatchSequence &&
            order.side != result.input.order.side && order.orderType == OrderType.LIMIT && order.timeInForce == TimeInForce.GTC
    }

    private fun matchesTrade(
        result: MatchingResultEnvelope,
        trade: TradeExecuted,
        makerPrice: Price,
    ): Boolean {
        val makerOrder = result.effects[1].origin.order
        val takerOrder = result.input.order
        return trade.marketId == result.stream.marketId && trade.engineSequence == result.engineSequenceBefore + 1 &&
            trade.makerOrderId == makerOrder.orderId && trade.takerOrderId == takerOrder.orderId &&
            trade.makerUserId == makerOrder.userId && trade.takerUserId == takerOrder.userId &&
            trade.side == takerOrder.side && trade.price == makerPrice
    }

    private fun matchesMarketTermination(
        result: MatchingResultEnvelope,
        quantity: Quantity,
        makerPrice: Price,
        makerBefore: Long,
        makerAfter: Long,
    ): Boolean {
        val taker = result.effects[0]
        val takerOrder = result.input.order
        if (takerOrder.orderType != OrderType.MARKET || taker.disposition != MatchingOrderDisposition.MARKET_TERMINATED) return false
        val termination = result.events[1] as? MarketOrderTerminated ?: return false
        val remaining = marketRemaining(takerOrder, quantity, termination.executedQuoteAmount, termination.actualFee) ?: return false
        if (termination.marketId != result.stream.marketId || termination.engineSequence != result.engineSequenceAfter ||
            termination.orderId != takerOrder.orderId || termination.userId != takerOrder.userId ||
            termination.side != takerOrder.side || termination.referencePrice != makerPrice ||
            termination.executedQuantity != quantity || !validCompactTerminationReason(takerOrder.side, termination.reason, remaining)
        ) {
            return false
        }
        return when (takerOrder.side) {
            Side.BUY -> {
                termination.unusedQuoteBudget == Amount(remaining) && termination.remainingQuantity == null &&
                    taker.afterQuantity == null && (makerAfter == 0L || termination.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED)
            }

            Side.SELL -> {
                termination.remainingQuantity == Quantity(remaining) && termination.unusedQuoteBudget == null &&
                    taker.afterQuantity == termination.remainingQuantity &&
                    quantity.value == minOf(requireNotNull(takerOrder.quantity).value, makerBefore)
            }
        }
    }

    private fun matchesLimitCompletion(
        result: MatchingResultEnvelope,
        quantity: Quantity,
        makerPrice: Price,
    ): Boolean {
        val taker = result.effects[0]
        val takerOrder = result.input.order
        val takerPrice = takerOrder.price ?: return false
        val timeInForce = takerOrder.timeInForce
        if (takerOrder.orderType != OrderType.LIMIT || quantity != takerOrder.quantity) return false
        if (taker.disposition != limitTakerDisposition(timeInForce) || taker.afterQuantity != Quantity.ZERO) return false
        if (takerOrder.side == Side.BUY && makerPrice > takerPrice) return false
        if (takerOrder.side == Side.SELL && makerPrice < takerPrice) return false
        if (timeInForce == TimeInForce.GTC) return true

        val termination = result.events[1] as? LimitOrderTerminated ?: return false
        return termination.marketId == result.stream.marketId && termination.engineSequence == result.engineSequenceAfter &&
            termination.orderId == takerOrder.orderId && termination.filledQuantity == quantity &&
            termination.cancelledQuantity == Quantity.ZERO && termination.timeInForce == timeInForce
    }

    fun limitTakerDisposition(timeInForce: TimeInForce): MatchingOrderDisposition =
        when (timeInForce) {
            TimeInForce.GTC, TimeInForce.GTD -> MatchingOrderDisposition.TERMINAL
            TimeInForce.IOC -> MatchingOrderDisposition.IOC_TERMINATED
            TimeInForce.FOK -> MatchingOrderDisposition.FOK_TERMINATED
        }

    fun marketRemaining(
        order: OrderAdmissionInput,
        quantity: Quantity,
        quote: Amount,
        fee: Amount,
    ): Long? {
        if (quantity.value == 0L || quote.value == 0L || fee > quote) return null
        return if (order.side == Side.BUY) {
            val budget = order.quoteBudget?.value ?: return null
            if (quote.value > budget || fee.value > budget - quote.value) return null
            budget - quote.value - fee.value
        } else {
            val initial = order.quantity?.value ?: return null
            if (quantity.value > initial) return null
            initial - quantity.value
        }
    }

    fun validCompactTerminationReason(
        side: Side,
        reason: MarketOrderTerminationReason,
        remaining: Long,
    ): Boolean =
        when (reason) {
            MarketOrderTerminationReason.QUANTITY_FILLED -> side == Side.SELL && remaining == 0L
            MarketOrderTerminationReason.BUDGET_EXHAUSTED -> side == Side.BUY
            MarketOrderTerminationReason.NO_LIQUIDITY, MarketOrderTerminationReason.PRICE_PROTECTION -> remaining > 0
            MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE -> false
        }

    fun compactTerminationReason(reason: MarketOrderTerminationReason): Int =
        when (reason) {
            MarketOrderTerminationReason.QUANTITY_FILLED -> SplitMarketTerminationReason.SPLIT_QUANTITY_FILLED_VALUE
            MarketOrderTerminationReason.BUDGET_EXHAUSTED -> SplitMarketTerminationReason.SPLIT_BUDGET_EXHAUSTED_VALUE
            MarketOrderTerminationReason.NO_LIQUIDITY -> SplitMarketTerminationReason.SPLIT_NO_LIQUIDITY_VALUE
            MarketOrderTerminationReason.PRICE_PROTECTION -> SplitMarketTerminationReason.SPLIT_PRICE_PROTECTION_VALUE
            MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE -> throw IllegalArgumentException("compact results require a trade")
        }

    fun compactCount(count: Int): Boolean = count == MAX_BATCH_ENTRIES || count == MAX_COMPACT_BATCH_ENTRIES

    fun makerDisposition(after: Long): MatchingOrderDisposition =
        if (after == 0L) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING
}
