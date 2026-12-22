package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.order.TimeInForce

/** 즉시 체결 가능한 수량을 처리하고 미체결 잔량을 취소한 IOC 주문의 종료 결과. */
data class LimitIocTerminated(
    override val marketId: MarketId,
    override val engineSequence: Long,
    override val orderId: OrderId,
    override val filledQuantity: Quantity,
    override val cancelledQuantity: Quantity,
) : LimitOrderTerminated() {
    override val timeInForce: TimeInForce get() = TimeInForce.IOC
}
