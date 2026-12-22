package com.exchange.core.api.trading.application.port

class OrderQueryWriteConflictException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
