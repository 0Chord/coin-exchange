package com.exchange.core.api.order.application.port

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId

class OrderReservationAlreadyExistsException(
    val marketId: MarketId,
    val orderId: OrderId,
) : IllegalStateException(
        "order reservation already exists: " +
            "marketId=${marketId.value}, " +
            "orderId=${orderId.value}",
    )
