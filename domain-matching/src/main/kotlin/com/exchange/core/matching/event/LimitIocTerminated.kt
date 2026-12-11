package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.order.TimeInForce

data class LimitIocTerminated(
    override val marketId: MarketId,
    override val engineSequence: Long,
    override val orderId: OrderId,
    override val filledQuantity: Quantity,
    override val cancelledQuantity: Quantity,
) : LimitOrderTerminated() {
    override val timeInForce: TimeInForce get() = TimeInForce.IOC
}
