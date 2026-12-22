package com.exchange.core.api.trading.application.port

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure

class OrderQueryLedgerException(
    val reason: OrderQueryRecoveryFailure,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
