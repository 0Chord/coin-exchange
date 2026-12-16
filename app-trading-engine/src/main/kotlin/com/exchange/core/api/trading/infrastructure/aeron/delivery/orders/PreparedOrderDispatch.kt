package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

internal data class PreparedOrderDispatch(
    val stream: OrderDispatchStream,
    val entryCount: Int,
    val frame: OrderDeliveryFrame,
)
