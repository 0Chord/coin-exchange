package com.exchange.core.trading.history

import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.trading.admission.OrderAdmissionInput

internal fun admissionCommand(order: OrderAdmissionInput) =
    SubmitOrderCommand(
        order.marketId,
        order.orderId,
        order.userId,
        order.side,
        order.orderType,
        order.timeInForce,
        order.price,
        order.quantity,
    )
