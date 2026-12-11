package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.order.TimeInForce

/** 전량을 즉시 체결하거나 전량을 취소한 FOK 주문의 종료 결과. */
data class LimitFokTerminated(
    override val marketId: MarketId,
    override val engineSequence: Long,
    override val orderId: OrderId,
    override val filledQuantity: Quantity,
    override val cancelledQuantity: Quantity,
) : LimitOrderTerminated() {
    override val timeInForce: TimeInForce get() = TimeInForce.FOK
}
