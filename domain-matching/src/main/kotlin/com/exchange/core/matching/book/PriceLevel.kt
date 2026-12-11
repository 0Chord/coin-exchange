package com.exchange.core.matching.book

import com.exchange.core.common.OrderId
import com.exchange.core.common.Price

/** 같은 가격의 대기 주문을 FIFO 순서로 보관한다. */
internal class PriceLevel(
    val price: Price,
) {
    /** LinkedHashMap은 삽입 순서를 유지하며 주문 ID로 평균 O(1)에 취소할 수 있다. */
    private val orders = LinkedHashMap<OrderId, BookOrder>()

    fun add(order: BookOrder) {
        require(order.price == price) {
            "order price must match price level"
        }

        orders[order.orderId] = order
    }

    fun remove(orderId: OrderId): BookOrder? = orders.remove(orderId)

    /** FIFO 첫 주문의 가변 참조를 반환한다. */
    fun firstOrder(): BookOrder? = orders.values.firstOrNull()

    /** 후보 계산 중 실제 상태를 바꾸지 않고 FIFO 순서대로 읽는다. */
    fun ordersInOrder(): Iterable<BookOrder> = orders.values

    fun isEmpty(): Boolean = orders.isEmpty()

    /** 취소 소유자 확인과 체결 대조에 쓰는 같은 가변 주문 참조를 반환한다. */
    fun get(orderId: OrderId): BookOrder? = orders[orderId]
}
