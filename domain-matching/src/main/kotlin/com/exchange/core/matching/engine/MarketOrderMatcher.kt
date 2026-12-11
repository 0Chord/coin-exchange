package com.exchange.core.matching.engine

import com.exchange.core.common.Amount
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.book.BookOrder
import com.exchange.core.matching.book.OrderBook
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedMarketBuyOrder
import com.exchange.core.matching.command.ValidatedMarketOrder
import com.exchange.core.matching.command.ValidatedMarketSellOrder
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultValidator

/** 가격 보호 폭과 매수 예산·매도 수량으로 체결 후보를 만들고 적용 전에 종료 경계를 검증한다. */
internal class MarketOrderMatcher {
    fun prepare(
        command: SubmitOrderCommand,
        marketOrder: ValidatedMarketOrder,
        book: OrderBook?,
        baseSequence: Long,
        maxEvents: Int,
        planToken: Any,
    ): BoundedSubmitPreparation {
        if (baseSequence == Long.MAX_VALUE) return BoundedSubmitPreparation.SequenceExhausted
        val market = marketOrder.market
        val draft = SubmitOrderPlanBuilder(command, baseSequence, maxEvents, planToken)
        var executedQuantity = 0L
        var executedQuote = 0L
        var actualFee = 0L
        var referencePrice: Price? = null
        val makers = (book?.oppositeOrders(command.side) ?: emptySequence()).iterator()

        val reason: MarketOrderTerminationReason
        while (true) {
            when (marketOrder) {
                is ValidatedMarketBuyOrder -> {
                    if (marketOrder.unusedBudget(executedQuote, actualFee).isZero()) {
                        reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                        break
                    }
                }

                is ValidatedMarketSellOrder -> {
                    if (executedQuantity == marketOrder.quantity.value) {
                        reason = MarketOrderTerminationReason.QUANTITY_FILLED
                        break
                    }
                }
            }
            if (!makers.hasNext()) {
                reason = MarketOrderTerminationReason.NO_LIQUIDITY
                break
            }
            val maker = makers.next()
            market.requireOrderUnits(maker.price, maker.remainingQuantity)
            if (referencePrice == null) referencePrice = maker.price
            if (!marketOrder.isPriceProtected(referencePrice, maker.price)) {
                reason = MarketOrderTerminationReason.PRICE_PROTECTION
                break
            }
            val quantity =
                when (marketOrder) {
                    is ValidatedMarketBuyOrder -> marketOrder.affordableQuantity(maker.price, maker.remainingQuantity, executedQuote)
                    is ValidatedMarketSellOrder -> minOf(Quantity(marketOrder.quantity.value - executedQuantity), maker.remainingQuantity)
                }
            if (quantity.isZero()) {
                reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                break
            }
            val failure = draft.appendTrade(maker, quantity)
            if (failure != null) return failure
            val quoteAmount = market.quoteAmount(maker.price, quantity)
            executedQuote = Math.addExact(executedQuote, quoteAmount.value)
            executedQuantity = Math.addExact(executedQuantity, quantity.value)
            actualFee = marketOrder.cumulativeFee(executedQuote)
            if (quantity < maker.remainingQuantity && marketOrder is ValidatedMarketBuyOrder) {
                reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                break
            }
        }
        val failure =
            draft.appendEvent { sequence ->
                MarketOrderTerminated(
                    marketId = command.marketId,
                    engineSequence = sequence,
                    orderId = command.orderId,
                    userId = command.userId,
                    side = command.side,
                    reason = reason,
                    executedQuantity = Quantity(executedQuantity),
                    executedQuoteAmount = Amount(executedQuote),
                    actualFee = Amount(actualFee),
                    remainingQuantity = (marketOrder as? ValidatedMarketSellOrder)?.let { Quantity(it.quantity.value - executedQuantity) },
                    unusedQuoteBudget = (marketOrder as? ValidatedMarketBuyOrder)?.unusedBudget(executedQuote, actualFee),
                    referencePrice = referencePrice,
                )
            }
        if (failure != null) return failure
        return draft.build(Quantity.ZERO)
    }

    /** 준비한 체결·합계는 직접 대조하고, 마지막 경계에서만 추가 체결 가능성을 확인한다. */
    fun validate(
        plan: SubmitOrderPlan,
        marketOrder: ValidatedMarketOrder,
        book: OrderBook?,
    ) {
        val command = plan.command
        check(plan.restingQuantity.isZero() && plan.events.size == plan.fills.size + 1) { "invalid market matching event count" }
        MatchingResultValidator.validateMarketEvents(
            command,
            marketOrder,
            plan.events.size,
            plan.firstEngineSequence,
            plan.lastEngineSequence,
            plan.events,
        )
        val ended = plan.events.last() as MarketOrderTerminated
        val makerCursor = (book?.oppositeOrders(command.side) ?: emptySequence()).iterator()
        val makers = if (plan.fills.size > 1) hashSetOf<OrderId>() else null
        var filledQuantity = 0L
        var referencePrice: Price? = null
        var partialMaker: BookOrder? = null
        for ((index, fill) in plan.fills.withIndex()) {
            val maker = fill.currentMaker(book, makerCursor, makers, command.orderId)
            check(fill.side != command.side && fill.filledQuantity.value > 0 && fill.filledQuantity <= fill.remainingQuantity) {
                "invalid market matching fill"
            }
            if (marketOrder is ValidatedMarketSellOrder) {
                val remaining = marketOrder.quantity.value - filledQuantity
                check(fill.filledQuantity.value == minOf(remaining, fill.remainingQuantity.value)) { "invalid market sell quantity" }
            }
            if (fill.filledQuantity < fill.remainingQuantity) {
                check(index == plan.fills.lastIndex) { "matching plan skips a partially filled maker" }
                partialMaker = maker
            }
            if (referencePrice == null) referencePrice = maker.price
            filledQuantity = Math.addExact(filledQuantity, fill.filledQuantity.value)
            val event = plan.events[index] as TradeExecuted
            check(fill.matchesTrade(event)) { "matching plan event does not match maker change" }
        }
        if (ended.remainingQuantity?.isZero() == true) return
        if (ended.unusedQuoteBudget?.isZero() == true) {
            check(ended.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) { "invalid exhausted market budget reason" }
            return
        }

        // 부분 매수의 다음 한 단위는 다음 주문이 아니라 같은 maker에 남아 있다.
        val boundaryMaker = partialMaker ?: if (makerCursor.hasNext()) makerCursor.next() else null
        if (boundaryMaker == null) {
            check(ended.reason == MarketOrderTerminationReason.NO_LIQUIDITY && ended.referencePrice == referencePrice) {
                "market matching liquidity boundary changed"
            }
            return
        }
        val market = marketOrder.market
        market.requireOrderUnits(boundaryMaker.price, boundaryMaker.remainingQuantity)
        if (referencePrice == null) referencePrice = boundaryMaker.price
        check(ended.referencePrice == referencePrice) { "market matching reference price changed" }
        if (!marketOrder.isPriceProtected(referencePrice, boundaryMaker.price)) {
            check(ended.reason == MarketOrderTerminationReason.PRICE_PROTECTION) { "market matching protection boundary changed" }
            return
        }
        check(marketOrder is ValidatedMarketBuyOrder && ended.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
            "market matching plan leaves an executable maker"
        }
        // 최대 수량을 다시 탐색하지 않는다. 한 step도 추가할 수 없으면 준비한 수량이 최대다.
        check(!marketOrder.canAffordAdditionalStep(boundaryMaker.price, ended.executedQuoteAmount.value)) {
            "market matching plan leaves an affordable quantity step"
        }
    }
}
