package com.exchange.core.matching.engine

import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.matching.book.BookOrder
import com.exchange.core.matching.book.OrderBook
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedLimitOrder
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.Side

/** 주문장을 읽어 GTC·IOC·FOK 지정가 후보를 만들고 적용 직전에 가격·FIFO 순서와 잔량을 대조한다. */
internal class LimitOrderMatcher {
    fun prepare(
        command: SubmitOrderCommand,
        limitOrder: ValidatedLimitOrder,
        book: OrderBook?,
        baseSequence: Long,
        maxEvents: Int,
        planToken: Any,
    ): BoundedSubmitPreparation {
        if (baseSequence == Long.MAX_VALUE) return BoundedSubmitPreparation.SequenceExhausted
        val draft = SubmitOrderPlanBuilder(command, baseSequence, maxEvents, planToken)
        val makers = book?.oppositeOrders(command.side) ?: emptySequence()
        var remaining = matchOppositeOrders(limitOrder, makers, draft) { failure -> return failure }

        if (limitOrder.isFillOrKill && !remaining.isZero()) {
            draft.discardTrades()
            remaining = limitOrder.quantity
        }
        if (limitOrder.isImmediate || !remaining.isZero()) {
            val failure = draft.appendEvent { sequence -> terminalOrRestingEvent(command, limitOrder, remaining, sequence) }
            if (failure != null) return failure
        }
        return draft.build(if (limitOrder.isImmediate) Quantity.ZERO else remaining)
    }

    private inline fun matchOppositeOrders(
        limitOrder: ValidatedLimitOrder,
        makers: Sequence<BookOrder>,
        draft: SubmitOrderPlanBuilder,
        onFailure: (BoundedSubmitPreparation) -> Nothing,
    ): Quantity {
        val fillOrKill = limitOrder.isFillOrKill
        var remaining = limitOrder.quantity
        var fillLimitFailure: BoundedSubmitPreparation? = null

        for (maker in makers) {
            if (!limitOrder.allowsExecutionPrice(maker.price)) break
            val quantity = minOf(remaining, maker.remainingQuantity)
            remaining -= quantity
            fillLimitFailure = fillLimitFailure ?: draft.appendTrade(maker, quantity)
            if (fillLimitFailure != null && (!fillOrKill || remaining.isZero())) onFailure(fillLimitFailure)
            if (remaining.isZero()) break
        }
        return remaining
    }

    private fun terminalOrRestingEvent(
        command: SubmitOrderCommand,
        limitOrder: ValidatedLimitOrder,
        remaining: Quantity,
        sequence: Long,
    ): MatchingEvent {
        if (!limitOrder.isImmediate) {
            return OrderEnteredBook(
                command.marketId,
                sequence,
                command.orderId,
                command.userId,
                command.side,
                limitOrder.price,
                remaining,
            )
        }
        val filled = limitOrder.quantity - remaining
        return if (limitOrder.isFillOrKill) {
            LimitFokTerminated(command.marketId, sequence, command.orderId, filled, remaining)
        } else {
            LimitIocTerminated(command.marketId, sequence, command.orderId, filled, remaining)
        }
    }

    fun validate(
        plan: SubmitOrderPlan,
        limitOrder: ValidatedLimitOrder,
        book: OrderBook?,
    ) {
        val hasEndEvent = limitOrder.isImmediate || !plan.restingQuantity.isZero()
        check(plan.events.size == plan.fills.size + if (hasEndEvent) 1 else 0) { "invalid matching plan event count" }
        if (plan.fills.isEmpty() && !limitOrder.isFillOrKill) {
            val bestPrice = if (plan.command.side == Side.BUY) book?.bestAsk() else book?.bestBid()
            check(bestPrice == null || !limitOrder.allowsExecutionPrice(bestPrice)) { "matching plan leaves a matchable maker" }
            validateEndEvent(plan, limitOrder, Quantity.ZERO, limitOrder.quantity)
            return
        }
        val makerCursor = (book?.oppositeOrders(plan.command.side) ?: emptySequence()).iterator()
        val filled = validateFills(plan, limitOrder, book, makerCursor)
        val remaining = limitOrder.quantity - filled
        validateRemainingBoundary(limitOrder, book, makerCursor, remaining)
        validateEndEvent(plan, limitOrder, filled, remaining)
    }

    private fun validateFills(
        plan: SubmitOrderPlan,
        limitOrder: ValidatedLimitOrder,
        book: OrderBook?,
        makerCursor: Iterator<BookOrder>,
    ): Quantity {
        val command = plan.command
        var filled = 0L
        val seenMakers = if (plan.fills.size > 1) HashSet.newHashSet<OrderId>(plan.fills.size) else null
        plan.fills.forEachIndexed { index, fill ->
            val maker = fill.currentMaker(book, makerCursor, seenMakers, command.orderId)
            command.marketDefinition?.requireExecutionUnits(fill.price, fill.filledQuantity)
            check(
                fill.side != command.side && limitOrder.allowsExecutionPrice(fill.price),
            ) { "invalid matching plan price or side" }
            val available = minOf(limitOrder.quantity.value - filled, maker.remainingQuantity.value)
            check(available > 0 && fill.filledQuantity.value == available) { "invalid matching plan fill quantity" }
            filled += available
            val event = plan.events[index]
            check(
                event is TradeExecuted && event.marketId == command.marketId &&
                    event.engineSequence == plan.eventSequenceAt(index) &&
                    event.takerOrderId == command.orderId && event.takerUserId == command.userId &&
                    event.side == command.side && fill.matchesTrade(event),
            ) { "matching plan event does not match maker change" }
        }
        return Quantity(filled)
    }

    private fun validateRemainingBoundary(
        limitOrder: ValidatedLimitOrder,
        book: OrderBook?,
        makerCursor: Iterator<BookOrder>,
        remaining: Quantity,
    ) {
        if (remaining.isZero()) return
        if (!limitOrder.isFillOrKill) {
            if (makerCursor.hasNext()) {
                check(!limitOrder.allowsExecutionPrice(makerCursor.next().price)) { "matching plan leaves a matchable maker" }
            }
            return
        }

        check(remaining == limitOrder.quantity) { "FOK matching plan has a partial fill" }
        var uncovered = remaining.value
        for (maker in makerCursor) {
            if (!limitOrder.allowsExecutionPrice(maker.price)) break
            check(book?.find(maker.orderId) === maker) { "matching plan maker index changed" }
            uncovered -= minOf(uncovered, maker.remainingQuantity.value)
            check(uncovered > 0) { "FOK matching plan discards a full fill" }
        }
    }

    private fun validateEndEvent(
        plan: SubmitOrderPlan,
        limitOrder: ValidatedLimitOrder,
        filled: Quantity,
        remaining: Quantity,
    ) {
        val command = plan.command
        if (limitOrder.isImmediate) {
            val ended = plan.events.last()
            check(
                plan.restingQuantity.isZero() && ended is LimitOrderTerminated && ended.timeInForce == limitOrder.timeInForce &&
                    ended.marketId == command.marketId && ended.engineSequence == plan.lastEngineSequence &&
                    ended.orderId == command.orderId && ended.filledQuantity == filled && ended.cancelledQuantity == remaining,
            ) { "invalid limit order matching termination" }
            return
        }
        check(plan.restingQuantity == remaining) { "matching plan quantity is not conserved" }
        if (!remaining.isZero()) {
            val event = plan.events.last()
            check(
                event is OrderEnteredBook && event.marketId == command.marketId &&
                    event.engineSequence == plan.eventSequenceAt(plan.fills.size) &&
                    event.orderId == command.orderId && event.userId == command.userId &&
                    event.side == command.side && event.price == limitOrder.price && event.remainingQuantity == plan.restingQuantity,
            ) { "matching plan resting event does not match remaining quantity" }
        }
    }
}
