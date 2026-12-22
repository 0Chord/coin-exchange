package com.exchange.core.matching.book

import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import java.util.TreeMap

/**
 * 한 마켓의 가격별 주문장. 매수는 높은 가격, 매도는 낮은 가격이 우선이며
 * 같은 가격의 FIFO 순서는 [PriceLevel]이 유지한다.
 */
internal class OrderBook {
    /** 매수는 높은 가격을 우선하도록 내림차순으로 관리한다. */
    private val bids = TreeMap<Price, PriceLevel>(compareByDescending { it.value })

    /** 매도는 낮은 가격을 우선하도록 오름차순으로 관리한다. */
    private val asks = TreeMap<Price, PriceLevel>()

    private val orderIndex = HashMap<OrderId, OrderRef>()

    private class OrderRef(
        val order: BookOrder,
        val priceLevel: PriceLevel,
    )

    /** 가격 레벨에 남은 주문을 넣고 취소 조회용 인덱스에 위치를 기록한다. */
    fun addRestingOrder(order: BookOrder) {
        val bookSide = bookSide(order.side)
        val priceLevel =
            bookSide.getOrPut(order.price) {
                PriceLevel(order.price)
            }

        priceLevel.add(order)
        orderIndex[order.orderId] = OrderRef(order, priceLevel)
    }

    fun cancel(orderId: OrderId): BookOrder? {
        val orderRef = orderIndex.remove(orderId) ?: return null
        return removeFromPriceLevel(orderRef)
    }

    fun bestBid(): Price? = if (bids.isEmpty()) null else bids.firstKey()

    fun bestAsk(): Price? = if (asks.isEmpty()) null else asks.firstKey()

    /** 가격 레벨에 들어 있는 같은 가변 주문 참조를 반환한다. */
    fun find(orderId: OrderId): BookOrder? = orderIndex[orderId]?.order

    /** 최우선 매수 가격 레벨의 내부 참조를 반환한다. */
    fun bestBidLevel(): PriceLevel? = bids.firstEntry()?.value

    /** 최우선 매도 가격 레벨의 내부 참조를 반환한다. */
    fun bestAskLevel(): PriceLevel? = asks.firstEntry()?.value

    /** 실제 주문을 변경하지 않고 반대편 가격·FIFO 순서로 읽는다. 엔진 내부에서만 사용한다. */
    fun oppositeOrders(takerSide: Side): Sequence<BookOrder> =
        when (takerSide) {
            Side.BUY -> asks
            Side.SELL -> bids
        }.values.asSequence().flatMap { it.ordersInOrder() }

    /** 매수 고가순, 매도 저가순으로 읽으며 각 가격의 FIFO를 유지한다. */
    fun restingOrdersInPriorityOrder(): Sequence<BookOrder> =
        (bids.values.asSequence() + asks.values.asSequence()).flatMap { level -> level.ordersInOrder() }

    /** maker 잔량을 줄이고 전량 체결되면 가격 레벨과 인덱스에서 제거한다. */
    fun fillMaker(
        orderId: OrderId,
        quantity: Quantity,
    ) {
        val orderRef = checkNotNull(orderIndex[orderId])
        val maker = orderRef.order
        maker.fill(quantity)
        if (!maker.isFilled()) return

        orderIndex.remove(orderId)
        removeFromPriceLevel(orderRef)
    }

    /** 빈 가격 레벨을 남겨 두면 bestBid/bestAsk가 빈 호가를 반환하므로 함께 제거한다. */
    private fun removeFromPriceLevel(orderRef: OrderRef): BookOrder? {
        val order = orderRef.order
        val priceLevel = orderRef.priceLevel
        val removedOrder = priceLevel.remove(order.orderId)
        if (priceLevel.isEmpty()) {
            bookSide(order.side).remove(priceLevel.price)
        }
        return removedOrder
    }

    private fun bookSide(side: Side): TreeMap<Price, PriceLevel> =
        when (side) {
            Side.BUY -> bids
            Side.SELL -> asks
        }
}
