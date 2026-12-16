package com.exchange.core.api.order.application.port

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId

class OrderReservationNotFoundException(
    val marketId: MarketId,
    val orderId: OrderId,
) : IllegalStateException(
        "order reservation not found: " +
            "marketId=${marketId.value}, " +
            "orderId=${orderId.value}",
    )
