package com.exchange.core.matching.engine

import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.book.BookOrder
import com.exchange.core.matching.book.OrderBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.Side

/** 실제 BookOrder를 대신해 후보가 보존하는 maker의 변경 전 값과 체결량. */
@ConsistentCopyVisibility
data class MakerFill internal constructor(
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val price: Price,
    val originalQuantity: Quantity,
    val remainingQuantity: Quantity,
    val filledQuantity: Quantity,
) {
    internal fun currentMaker(
        book: OrderBook?,
        makerCursor: Iterator<BookOrder>,
        seenMakers: MutableSet<OrderId>?,
        takerOrderId: OrderId,
    ): BookOrder {
        check(makerCursor.hasNext()) { "matching plan maker is missing" }
        val maker = makerCursor.next()
        check(matches(maker)) { "matching plan maker or price/FIFO position changed" }
        check(book?.find(orderId) === maker) { "matching plan maker index changed" }
        check((seenMakers == null || seenMakers.add(orderId)) && orderId != takerOrderId) { "invalid matching plan maker" }
        return maker
    }

    internal fun matchesTrade(event: TradeExecuted): Boolean =
        event.makerOrderId == orderId && event.makerUserId == userId &&
            event.price == price && event.quantity == filledQuantity

    private fun matches(order: BookOrder): Boolean =
        orderId == order.orderId && userId == order.userId && side == order.side &&
            price == order.price && originalQuantity == order.originalQuantity &&
            remainingQuantity == order.remainingQuantity
}
