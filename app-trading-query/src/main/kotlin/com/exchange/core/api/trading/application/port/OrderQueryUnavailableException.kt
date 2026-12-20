package com.exchange.core.api.trading.application.port

class OrderQueryUnavailableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
