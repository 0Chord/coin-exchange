package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

internal data class OrderFlight(
    val stream: OrderDispatchStream,
    val input: FundsOrderDispatch,
    val through: Long,
    val epoch: Long,
    val bytes: Int,
    val sentAt: Long,
) {
    val entryCount: Int get() = (through - input.dispatchSequence + 1).toInt()
}
