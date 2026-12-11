package com.exchange.core.matching.book

import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import java.util.TreeMap

/**
 * 한 마켓의 가격별 주문장. 매수는 높은 가격, 매도는 낮은 가격이 우선이며
 * 같은 가격의 FIFO 순서는 [PriceLevel]이 유지한다.
 *
 * 자료구조 예시와 상태 소유는 저장소 `engineering/flow-and-scope-contract.md`의
 * ‘내부 주문장의 구조와 공유 참조’에서 설명한다.
 */
internal class OrderBook {
    /** 매수는 높은 가격을 우선하도록 내림차순으로 관리한다. */
    private val bids = TreeMap<Price, PriceLevel>(compareByDescending { it.value })

    /** 매도는 낮은 가격을 우선하도록 오름차순으로 관리한다. */
    private val asks = TreeMap<Price, PriceLevel>()

    /** orderId로 대기 주문의 side와 price를 찾는 취소·조회용 인덱스. */
    private val orderIndex = HashMap<OrderId, OrderRef>()

    private data class OrderRef(
        val side: Side,
        val price: Price,
    )

    /** 가격 레벨에 남은 주문을 넣고 취소 조회용 인덱스에 위치를 기록한다. */
    fun addRestingOrder(order: BookOrder) {
        val bookSide = bookSide(order.side)
        val priceLevel =
            bookSide.getOrPut(order.price) {
                PriceLevel(order.price)
            }

        priceLevel.add(order)
        orderIndex[order.orderId] =
            OrderRef(
                side = order.side,
                price = order.price,
            )
    }

    fun cancel(orderId: OrderId): BookOrder? {
        // 인덱스를 먼저 제거해 이후 조회가 취소된 주문을 반환하지 않도록 한다.
        val orderRef = orderIndex.remove(orderId) ?: return null
        val bookSide = bookSide(orderRef.side)
        val priceLevel = bookSide[orderRef.price] ?: return null

        val removedOrder = priceLevel.remove(orderId)

        // 마지막 주문까지 제거된 빈 가격 레벨은 best bid/ask 탐색에서 제외한다.
        if (priceLevel.isEmpty()) {
            bookSide.remove(orderRef.price)
        }

        return removedOrder
    }

    fun bestBid(): Price? = bids.firstEntry()?.key

    fun bestAsk(): Price? = asks.firstEntry()?.key

    /** 가격 레벨에 들어 있는 같은 가변 주문 참조를 반환한다. */
    fun find(orderId: OrderId): BookOrder? {
        val orderRef = orderIndex[orderId] ?: return null
        val priceLevel = bookSide(orderRef.side)[orderRef.price] ?: return null

        return priceLevel.get(orderId)
    }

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

    /**
     * maker 잔량을 줄이고 전량 체결되면 가격 레벨과 인덱스에서 제거한다.
     * 빈 가격 레벨도 제거해 최우선 호가 탐색에서 제외한다.
     */
    fun fillMaker(
        orderId: OrderId,
        quantity: Quantity,
    ) {
        val maker = checkNotNull(find(orderId))
        maker.fill(quantity)
        if (!maker.isFilled()) return

        val bookSide = bookSide(maker.side)
        val priceLevel = bookSide[maker.price] ?: return
        priceLevel.remove(orderId)
        orderIndex.remove(orderId)

        if (priceLevel.isEmpty()) {
            bookSide.remove(maker.price)
        }
    }

    private fun bookSide(side: Side): TreeMap<Price, PriceLevel> =
        when (side) {
            Side.BUY -> bids
            Side.SELL -> asks
        }
}
