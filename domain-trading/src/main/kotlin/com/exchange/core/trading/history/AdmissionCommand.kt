package com.exchange.core.trading.history

import com.exchange.core.market.MarketDefinition
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.order.OrderAdmissionInput

internal fun admissionCommand(
    order: OrderAdmissionInput,
    market: MarketDefinition,
) = SubmitOrderCommand(
    order.marketId,
    order.orderId,
    order.userId,
    order.side,
    order.orderType,
    order.timeInForce,
    order.price,
    order.quantity,
    marketDefinition = market.takeIf { it.orderPolicy != null || it.rules != null },
)
