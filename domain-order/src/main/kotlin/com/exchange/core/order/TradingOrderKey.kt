package com.exchange.core.order

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.order.reservation.OrderReservation

data class TradingOrderKey(
    val marketId: MarketId,
    val orderId: OrderId,
) {
    constructor(reservation: OrderReservation) : this(reservation.marketId, reservation.orderId)
}
