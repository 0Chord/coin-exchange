package com.exchange.core.matching.engine

import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.matching.book.OrderBook
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedLimitOrder
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted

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
        val initialQuantity = limitOrder.quantity
        val fillOrKill = limitOrder.isFillOrKill
        var remaining = initialQuantity
        var fillLimitFailure: BoundedSubmitPreparation? = null

        // 없는 마켓을 읽을 때 getOrPut으로 빈 주문장을 만들지 않는다.
        val makers = book?.oppositeOrders(command.side) ?: emptySequence()
        for (maker in makers) {
            if (!limitOrder.allowsExecutionPrice(maker.price)) break
            val quantity = minOf(remaining, maker.remainingQuantity)
            remaining -= quantity
            val failure = fillLimitFailure ?: draft.appendTrade(maker, quantity)
            if (failure != null) {
                if (!fillOrKill || remaining.isZero()) return failure
                // 전량 가능 여부를 끝까지 보되 이벤트 한도를 넘은 후보는 만들지 않는다.
                fillLimitFailure = failure
                continue
            }
            if (remaining.isZero()) break
        }
        if (fillOrKill && !remaining.isZero()) {
            // 수량 부족의 결과에는 체결 후보를 포함하지 않으므로 종료 한 건만 필요하다.
            draft.discardTrades()
            remaining = initialQuantity
        }
        val immediate = limitOrder.isImmediate
        if (immediate) {
            val filled = initialQuantity - remaining
            val failure =
                draft.appendEvent { sequence ->
                    if (fillOrKill) {
                        LimitFokTerminated(command.marketId, sequence, command.orderId, filled, remaining)
                    } else {
                        LimitIocTerminated(command.marketId, sequence, command.orderId, filled, remaining)
                    }
                }
            if (failure != null) return failure
        } else if (!remaining.isZero()) {
            val failure =
                draft.appendEvent { sequence ->
                    OrderEnteredBook(
                        command.marketId,
                        sequence,
                        command.orderId,
                        command.userId,
                        command.side,
                        limitOrder.price,
                        remaining,
                    )
                }
            if (failure != null) return failure
        }
        return draft.build(if (immediate) Quantity.ZERO else remaining)
    }

    fun validate(
        plan: SubmitOrderPlan,
        limitOrder: ValidatedLimitOrder,
        book: OrderBook?,
    ) {
        val command = plan.command
        val initialQuantity = limitOrder.quantity
        val immediate = limitOrder.isImmediate
        val fillOrKill = limitOrder.isFillOrKill
        val hasResting = !plan.restingQuantity.isZero()
        val hasEndEvent = immediate || hasResting
        check(plan.events.size == plan.fills.size + if (hasEndEvent) 1 else 0) { "invalid matching plan event count" }
        val makerCursor = (book?.oppositeOrders(command.side) ?: emptySequence()).iterator()
        var filled = 0L
        val makers = if (plan.fills.size > 1) hashSetOf<OrderId>() else null
        plan.fills.forEachIndexed { index, fill ->
            val maker = fill.currentMaker(book, makerCursor, makers, command.orderId)
            check(
                fill.side != command.side && limitOrder.allowsExecutionPrice(fill.price),
            ) { "invalid matching plan price or side" }
            val available = minOf(initialQuantity.value - filled, maker.remainingQuantity.value)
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
        val remaining = Quantity(initialQuantity.value - filled)
        if (fillOrKill) {
            if (filled == 0L) {
                // 종료만 하는 계획은 maker 체결 내역이 없으므로 현재 호가로 전량 불가를 대조한다.
                var uncovered = remaining.value
                for (maker in makerCursor) {
                    if (!limitOrder.allowsExecutionPrice(maker.price)) break
                    check(book?.find(maker.orderId) === maker) { "matching plan maker index changed" }
                    uncovered -= minOf(uncovered, maker.remainingQuantity.value)
                    check(uncovered > 0) { "FOK matching plan discards a full fill" }
                }
            } else {
                check(remaining.isZero()) { "FOK matching plan has a partial fill" }
            }
        } else if (!remaining.isZero() && makerCursor.hasNext()) {
            check(!limitOrder.allowsExecutionPrice(makerCursor.next().price)) { "matching plan leaves a matchable maker" }
        }
        if (immediate) {
            val ended = plan.events.last()
            check(
                !hasResting && ended is LimitOrderTerminated && ended.timeInForce == limitOrder.timeInForce &&
                    ended.marketId == command.marketId && ended.engineSequence == plan.lastEngineSequence &&
                    ended.orderId == command.orderId && ended.filledQuantity.value == filled && ended.cancelledQuantity == remaining,
            ) { "invalid limit order matching termination" }
            return
        }
        check(plan.restingQuantity == remaining) { "matching plan quantity is not conserved" }
        if (hasResting) {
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
