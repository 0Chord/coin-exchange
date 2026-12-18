package com.exchange.core.trading.protocol

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultValidator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.calculateMarketOrderFee
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.topology.TradingMarketContext

internal object MatchingFillValidation {
    fun validate(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
        taker: MatchingOrderEffect,
    ): Int {
        require(result.reason == null && result.eventCount > 0)
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, result.eventCount.toLong()))
        MatchingResultValidator.validateCompleteEvents(
            MatchingInputValidation.command(result.input),
            result.eventCount,
            Math.addExact(result.engineSequenceBefore, 1),
            result.engineSequenceAfter,
            result.events,
        )
        val lastEvent = result.events.last()
        val tradeCount = if (lastEvent is TradeExecuted) result.eventCount else result.eventCount - 1
        require(result.effects.size == tradeCount + 1)
        var takerRemaining = taker.beforeQuantity?.value
        var executedQuantity = 0L
        for (index in 0 until tradeCount) {
            val trade = result.events[index] as TradeExecuted
            val maker = result.effects[index + 1]
            val makerAfter = requireMakerFill(result, context, trade, maker, takerRemaining)
            if (index < tradeCount - 1) {
                require(makerAfter.isZero()) { "result skips visible maker quantity" }
            }
            if (!makerAfter.isZero() && isMarketBuy(result)) {
                require(lastEvent is MarketOrderTerminated && lastEvent.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
                    "market buy with remaining maker quantity must exhaust its budget"
                }
                requireMarketBuyCannotAfford(
                    result.input,
                    trade.price,
                    Quantity(context.market.quantityStep),
                    lastEvent.executedQuoteAmount.value,
                )
            }
            takerRemaining = takerRemaining?.let { remaining -> Math.subtractExact(remaining, trade.quantity.value) }
            executedQuantity = Math.addExact(executedQuantity, trade.quantity.value)
            if (index > 0) requireFifo(result.effects[index], maker)
        }
        require(taker.afterQuantity?.value == takerRemaining)
        when (lastEvent) {
            is MarketOrderTerminated -> requireMarketEnd(result, context, lastEvent, executedQuantity, takerRemaining)
            is LimitOrderTerminated -> requireLimitEnd(result, lastEvent, executedQuantity, takerRemaining)
            else -> requireRestingOrFilled(taker, lastEvent is OrderEnteredBook, takerRemaining)
        }
        return tradeCount
    }

    private fun requireMakerFill(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
        trade: TradeExecuted,
        maker: MatchingOrderEffect,
        takerRemaining: Long?,
    ): Quantity {
        val makerBefore = requireNotNull(maker.beforeQuantity)
        val makerAfter = requireNotNull(maker.afterQuantity)
        require(
            maker.origin.dispatchSequence < result.input.dispatchSequence &&
                maker.origin.admissionSequence < result.input.admissionSequence,
        )
        require(
            maker.orderId == trade.makerOrderId && maker.userId == trade.makerUserId && maker.side != result.input.order.side,
        )
        require(maker.origin.order.canRest()) {
            "a market order cannot be a resting maker"
        }
        require(trade.price == maker.origin.order.price && trade.quantity <= makerBefore)
        if (takerRemaining != null) {
            require(trade.quantity.value == minOf(takerRemaining, makerBefore.value)) {
                "result skips visible maker quantity"
            }
        }
        context.market.requireExecutionUnits(trade.price, trade.quantity)
        maker.origin.context.market
            .requireOrderUnits(trade.price, trade.quantity)
        require(makerAfter.value == Math.subtractExact(makerBefore.value, trade.quantity.value))
        require(
            maker.disposition ==
                if (makerAfter.isZero()) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING,
        )
        return makerAfter
    }

    private fun requireFifo(
        previous: MatchingOrderEffect,
        maker: MatchingOrderEffect,
    ) {
        if (previous.origin.order.price == maker.origin.order.price) {
            require(previous.origin.marketAdmissionSequence < maker.origin.marketAdmissionSequence) { "maker FIFO differs" }
        }
    }

    private fun isMarketBuy(result: MatchingResultEnvelope): Boolean =
        result.input.order.orderType == OrderType.MARKET && result.input.order.side == Side.BUY

    private fun requireMarketEnd(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
        terminated: MarketOrderTerminated,
        executedQuantity: Long,
        takerRemaining: Long?,
    ) {
        require(result.input.order.orderType == OrderType.MARKET)
        require(result.effects.first().disposition == MatchingOrderDisposition.MARKET_TERMINATED)
        require(terminated.executedQuantity.value == executedQuantity && terminated.remainingQuantity?.value == takerRemaining)
        if (isMarketBuy(result) && result.eventCount == 1 && terminated.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
            requireMarketBuyCannotAfford(
                result.input,
                requireNotNull(terminated.referencePrice),
                Quantity(context.market.quantityStep),
                previousQuote = 0,
            )
        }
    }

    private fun requireLimitEnd(
        result: MatchingResultEnvelope,
        limitTermination: LimitOrderTerminated,
        executedQuantity: Long,
        takerRemaining: Long?,
    ) {
        require(
            result.input.order.orderType == OrderType.LIMIT && result.input.order.timeInForce == limitTermination.timeInForce,
        )
        val disposition =
            if (limitTermination.timeInForce == TimeInForce.FOK) {
                MatchingOrderDisposition.FOK_TERMINATED
            } else {
                MatchingOrderDisposition.IOC_TERMINATED
            }
        require(result.effects.first().disposition == disposition)
        require(limitTermination.filledQuantity.value == executedQuantity)
        require(limitTermination.cancelledQuantity.value == takerRemaining)
    }

    private fun requireRestingOrFilled(
        taker: MatchingOrderEffect,
        enteredBook: Boolean,
        takerRemaining: Long?,
    ) {
        require(taker.origin.order.canRest())
        val expectedDisposition =
            if (takerRemaining == 0L) {
                MatchingOrderDisposition.TERMINAL
            } else {
                MatchingOrderDisposition.RESTING
            }
        require(taker.disposition == expectedDisposition)
        require(enteredBook == (requireNotNull(takerRemaining) > 0))
    }

    /** 마지막 maker의 수량이 남으면 한 step을 더 살 예산이 없는지 확인한다. */
    private fun requireMarketBuyCannotAfford(
        input: FundsOrderDispatch,
        price: Price,
        quantity: Quantity,
        previousQuote: Long,
    ) {
        val market = input.context.market
        val budget = requireNotNull(input.order.quoteBudget).value
        val quoteAmount =
            try {
                market.quoteAmount(price, quantity).value
            } catch (_: IllegalArgumentException) {
                return
            }
        if (quoteAmount > budget - previousQuote) return
        val totalQuote = previousQuote + quoteAmount
        val feeRate =
            input.context.feePolicySnapshot
                .rateFor(LiquidityRole.TAKER)
                .partsPerMillion
        val totalFee = calculateMarketOrderFee(Amount(totalQuote), feeRate).value
        require(totalFee > budget - totalQuote) { "market buy leaves an affordable maker quantity" }
    }
}
