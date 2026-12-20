package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

class BoundedGatewayConnectionLost(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
