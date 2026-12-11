package com.exchange.core.matching.engine

import com.exchange.core.common.Quantity
import com.exchange.core.matching.book.BookOrder
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.TradeExecuted

/** 이벤트를 만들기 전에 개수 한도와 순번 소진을 검사하며 한 주문의 후보를 모은다. */
internal class SubmitOrderPlanBuilder(
    private val command: SubmitOrderCommand,
    private val baseSequence: Long,
    private val maxEvents: Int,
    private val planToken: Any,
) {
    private val fills = mutableListOf<MakerFill>()
    private val events = mutableListOf<MatchingEvent>()

    fun appendTrade(
        maker: BookOrder,
        quantity: Quantity,
    ): BoundedSubmitPreparation? {
        val failure =
            appendEvent { sequence ->
                TradeExecuted(
                    marketId = command.marketId,
                    engineSequence = sequence,
                    makerOrderId = maker.orderId,
                    takerOrderId = command.orderId,
                    makerUserId = maker.userId,
                    takerUserId = command.userId,
                    side = command.side,
                    price = maker.price,
                    quantity = quantity,
                )
            }
        if (failure != null) return failure

        fills +=
            MakerFill(
                orderId = maker.orderId,
                userId = maker.userId,
                side = maker.side,
                price = maker.price,
                originalQuantity = maker.originalQuantity,
                remainingQuantity = maker.remainingQuantity,
                filledQuantity = quantity,
            )
        return null
    }

    inline fun appendEvent(eventAt: (Long) -> MatchingEvent): BoundedSubmitPreparation? {
        val offset = events.size.toLong() + 1
        if (baseSequence > Long.MAX_VALUE - offset) return BoundedSubmitPreparation.SequenceExhausted
        if (events.size == maxEvents) return BoundedSubmitPreparation.TooLarge
        events += eventAt(baseSequence + offset)
        return null
    }

    fun discardTrades() {
        fills.clear()
        events.clear()
    }

    fun build(restingQuantity: Quantity): BoundedSubmitPreparation.Prepared =
        BoundedSubmitPreparation.Prepared(SubmitOrderPlan(planToken, baseSequence, command, fills, restingQuantity, events))
}
