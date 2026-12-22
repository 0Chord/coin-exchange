package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

internal class BoundedGatewayException(
    val code: String,
    val possiblySubmitted: Boolean,
) : IllegalStateException(code)
