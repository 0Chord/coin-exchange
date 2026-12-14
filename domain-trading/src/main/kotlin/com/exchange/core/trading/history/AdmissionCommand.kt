package com.exchange.core.trading.history

import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.trading.admission.OrderAdmissionInput

internal fun OrderAdmissionInput.toAdmissionCommand() =
    SubmitOrderCommand(marketId, orderId, userId, side, orderType, timeInForce, price, quantity)
