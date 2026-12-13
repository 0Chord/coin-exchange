package com.exchange.core.matching.engine

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.matching.book.BookOrder
import com.exchange.core.matching.book.OrderBook
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.Side

/** 주문장이 비었거나 첫 명령이 취소 거절이어도 마켓의 마지막 순번은 유지한다. */
internal class MarketState {
    var lastEngineSequence = 0L
        private set

    var book: OrderBook? = null
        private set

    private var seenOrderIds: MutableSet<OrderId>? = null

    fun requireNewOrderId(orderId: OrderId) {
        require(seenOrderIds?.contains(orderId) != true) { "order already exists" }
    }

    fun submitBaseSequence(orderId: OrderId): Long {
        requireNewOrderId(orderId)
        return lastEngineSequence
    }

    fun releaseTerminalOrderIdentity(orderId: OrderId) {
        check(book?.find(orderId) == null) { "cannot release a resting order identity" }
        val seen = seenOrderIds ?: return
        seen.remove(orderId)
        if (seen.isEmpty()) seenOrderIds = null
    }

    fun apply(plan: SubmitOrderPlan) {
        val command = plan.command
        val restingOrder =
            if (plan.restingQuantity.isZero()) {
                null
            } else {
                BookOrder(
                    command.orderId,
                    command.userId,
                    command.side,
                    requireNotNull(command.price),
                    requireNotNull(command.quantity),
                    plan.restingQuantity,
                )
            }
        val orderBook = book ?: OrderBook().also { book = it }
        val seen = seenOrderIds ?: HashSet<OrderId>().also { seenOrderIds = it }
        seen.add(command.orderId)
        for (fill in plan.fills) {
            orderBook.fillMaker(fill.orderId, fill.filledQuantity)
        }
        if (restingOrder != null) orderBook.addRestingOrder(restingOrder)
        lastEngineSequence = plan.lastEngineSequence
    }

    fun apply(plan: CancelOrderPlan) {
        if (plan.event is OrderCancelled) {
            checkNotNull(book?.cancel(plan.command.orderId)) { "order disappeared while cancelling" }
        }
        lastEngineSequence = plan.lastEngineSequence
    }

    fun activeCheckpoint(marketId: MarketId): MatchingCheckpoint.Market {
        val orders =
            book
                ?.restingOrdersInPriorityOrder()
                .orEmpty()
                .map { order ->
                    MatchingCheckpoint.Order(
                        order.orderId,
                        order.userId,
                        order.side,
                        order.price,
                        order.originalQuantity,
                        order.remainingQuantity,
                    )
                }.toList()
        return MatchingCheckpoint.Market(marketId, lastEngineSequence, orders)
    }

    companion object {
        fun restore(market: MatchingCheckpoint.Market): MarketState {
            val state = MarketState()
            state.lastEngineSequence = market.lastEngineSequence
            if (market.orders.isEmpty()) return state

            val book = OrderBook()
            val orderIds = HashSet.newHashSet<OrderId>(market.orders.size)
            var previous: MatchingCheckpoint.Order? = null
            for (order in market.orders) {
                require(orderIds.add(order.orderId)) { "duplicate checkpoint resting order" }
                if (previous != null) requireCheckpointPriority(previous, order)
                book.addRestingOrder(
                    BookOrder(order.orderId, order.userId, order.side, order.price, order.originalQuantity, order.remainingQuantity),
                )
                previous = order
            }
            val bid = book.bestBid()
            val ask = book.bestAsk()
            require(bid == null || ask == null || bid < ask) { "checkpoint contains crossed books" }
            state.book = book
            state.seenOrderIds = orderIds
            return state
        }

        private fun requireCheckpointPriority(
            previous: MatchingCheckpoint.Order,
            order: MatchingCheckpoint.Order,
        ) {
            if (previous.side != order.side) {
                require(previous.side == Side.BUY && order.side == Side.SELL) { "checkpoint bids must precede asks" }
                return
            }
            val inPriceOrder =
                when (order.side) {
                    Side.BUY -> previous.price >= order.price
                    Side.SELL -> previous.price <= order.price
                }
            require(inPriceOrder) { "checkpoint price priority is invalid" }
        }
    }
}
