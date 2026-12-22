package com.exchange.core.api.trading.application.port

class OrderQueryInconsistentException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
