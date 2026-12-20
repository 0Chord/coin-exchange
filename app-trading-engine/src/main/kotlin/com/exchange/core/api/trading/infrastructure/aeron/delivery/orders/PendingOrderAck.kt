package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck

internal data class PendingOrderAck(
    val stream: OrderDispatchStream,
    val epoch: Long,
    val ack: FundsMatchingAppliedAck,
    val frame: OrderDeliveryFrame,
)
