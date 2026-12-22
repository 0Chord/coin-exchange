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
        val buy = marketOrder as? ValidatedMarketBuyOrder
        val sell = marketOrder as? ValidatedMarketSellOrder
        val draft = SubmitOrderPlanBuilder(command, baseSequence, maxEvents, planToken)
        var executedQuantity = 0L
        var executedQuote = 0L
        var feeAtQuoteLimit = 0L
        var referencePrice: Price? = null
        var reason: MarketOrderTerminationReason? = null
        val makers = (book?.oppositeOrders(command.side) ?: emptySequence()).iterator()

        while (reason == null && makers.hasNext()) {
            val maker = makers.next()
            market.requireExecutionUnits(maker.price, maker.remainingQuantity)
            if (referencePrice == null) {
                referencePrice = maker.price
                if (sell != null && !sell.acceptsReferencePrice(referencePrice)) {
                    reason = MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE
                    break
                }
            }
            if (!marketOrder.isPriceProtected(referencePrice, maker.price)) {
                reason = MarketOrderTerminationReason.PRICE_PROTECTION
                break
            }
            val quantity = executableQuantity(marketOrder, maker, executedQuantity, executedQuote)
            if (quantity.isZero()) {
                reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                break
            }
            draft.appendTrade(maker, quantity)?.let { return it }
            val quoteAmount = market.quoteAmount(maker.price, quantity)
            executedQuote = Math.addExact(executedQuote, quoteAmount.value)
            executedQuantity = Math.addExact(executedQuantity, quantity.value)
            val atLimit = buy != null && executedQuote == buy.maximumQuote
            if (atLimit) feeAtQuoteLimit = buy.cumulativeFee(executedQuote)
            reason =
                completionAfterFill(
                    marketOrder,
                    executedQuantity,
                    partialMaker = quantity < maker.remainingQuantity,
                    budgetSpent = atLimit && buy.unusedBudget(executedQuote, feeAtQuoteLimit).isZero(),
                )
        }

        val actualFee = if (buy != null && executedQuote == buy.maximumQuote) feeAtQuoteLimit else marketOrder.cumulativeFee(executedQuote)
        val failure =
            draft.appendEvent { sequence ->
                MarketOrderTerminated(
                    marketId = command.marketId,
                    engineSequence = sequence,
                    orderId = command.orderId,
                    userId = command.userId,
                    side = command.side,
                    reason = reason ?: MarketOrderTerminationReason.NO_LIQUIDITY,
                    executedQuantity = Quantity(executedQuantity),
                    executedQuoteAmount = Amount(executedQuote),
                    actualFee = Amount(actualFee),
                    remainingQuantity = sell?.let { Quantity(it.quantity.value - executedQuantity) },
                    unusedQuoteBudget = buy?.unusedBudget(executedQuote, actualFee),
                    referencePrice = referencePrice,
                )
            }
        return failure ?: draft.build(Quantity.ZERO)
    }

    private fun executableQuantity(
        order: ValidatedMarketOrder,
        maker: BookOrder,
        executedQuantity: Long,
        executedQuote: Long,
    ): Quantity =
        when (order) {
            is ValidatedMarketBuyOrder -> order.affordableQuantity(maker.price, maker.remainingQuantity, executedQuote)
            is ValidatedMarketSellOrder -> minOf(Quantity(order.quantity.value - executedQuantity), maker.remainingQuantity)
        }

    private fun completionAfterFill(
        order: ValidatedMarketOrder,
        executedQuantity: Long,
        partialMaker: Boolean,
        budgetSpent: Boolean,
    ): MarketOrderTerminationReason? =
        when (order) {
            is ValidatedMarketBuyOrder -> {
                if (partialMaker || budgetSpent) {
                    MarketOrderTerminationReason.BUDGET_EXHAUSTED
                } else {
                    null
                }
            }

            is ValidatedMarketSellOrder -> {
                if (executedQuantity == order.quantity.value) MarketOrderTerminationReason.QUANTITY_FILLED else null
            }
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
        val partialMaker = validateFills(plan, marketOrder, book, makerCursor)
        if (ended.remainingQuantity?.isZero() == true) return
        if (ended.unusedQuoteBudget?.isZero() == true) {
            check(ended.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) { "invalid exhausted market budget reason" }
            return
        }

        val boundaryMaker = partialMaker ?: if (makerCursor.hasNext()) makerCursor.next() else null
        validateBoundary(marketOrder, ended, plan.fills.firstOrNull()?.price, boundaryMaker)
    }

    private fun validateFills(
        plan: SubmitOrderPlan,
        marketOrder: ValidatedMarketOrder,
        book: OrderBook?,
        makerCursor: Iterator<BookOrder>,
    ): BookOrder? {
        val command = plan.command
        val seenMakers = if (plan.fills.size > 1) HashSet.newHashSet<OrderId>(plan.fills.size) else null
        var filledQuantity = 0L
        var partialMaker: BookOrder? = null
        for ((index, fill) in plan.fills.withIndex()) {
            val maker = fill.currentMaker(book, makerCursor, seenMakers, command.orderId)
            validateFillQuantity(marketOrder, fill, filledQuantity)
            if (fill.filledQuantity < fill.remainingQuantity) {
                check(index == plan.fills.lastIndex) { "matching plan skips a partially filled maker" }
                partialMaker = maker
            }
            filledQuantity = Math.addExact(filledQuantity, fill.filledQuantity.value)
            val event = plan.events[index] as TradeExecuted
            check(fill.matchesTrade(event)) { "matching plan event does not match maker change" }
        }
        return partialMaker
    }

    private fun validateFillQuantity(
        order: ValidatedMarketOrder,
        fill: MakerFill,
        filledQuantity: Long,
    ) {
        check(fill.side != order.side && fill.filledQuantity.value > 0 && fill.filledQuantity <= fill.remainingQuantity) {
            "invalid market matching fill"
        }
        if (order is ValidatedMarketSellOrder) {
            val remaining = order.quantity.value - filledQuantity
            check(fill.filledQuantity.value == minOf(remaining, fill.remainingQuantity.value)) { "invalid market sell quantity" }
        }
    }

    private fun validateBoundary(
        marketOrder: ValidatedMarketOrder,
        ended: MarketOrderTerminated,
        firstFillPrice: Price?,
        boundaryMaker: BookOrder?,
    ) {
        if (boundaryMaker == null) {
            check(ended.reason == MarketOrderTerminationReason.NO_LIQUIDITY && ended.referencePrice == firstFillPrice) {
                "market matching liquidity boundary changed"
            }
            return
        }
        val market = marketOrder.market
        market.requireExecutionUnits(boundaryMaker.price, boundaryMaker.remainingQuantity)
        val referencePrice = firstFillPrice ?: boundaryMaker.price
        check(ended.referencePrice == referencePrice) { "market matching reference price changed" }
        if (ended.reason == MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE) {
            check(firstFillPrice == null && marketOrder is ValidatedMarketSellOrder && !marketOrder.acceptsReferencePrice(referencePrice))
            return
        }
        if (!marketOrder.isPriceProtected(referencePrice, boundaryMaker.price)) {
            check(ended.reason == MarketOrderTerminationReason.PRICE_PROTECTION) { "market matching protection boundary changed" }
            return
        }
        check(marketOrder is ValidatedMarketBuyOrder && ended.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
            "market matching plan leaves an executable maker"
        }
        check(!marketOrder.canAffordAdditionalStep(boundaryMaker.price, ended.executedQuoteAmount.value)) {
            "market matching plan leaves an affordable quantity step"
        }
    }
}
