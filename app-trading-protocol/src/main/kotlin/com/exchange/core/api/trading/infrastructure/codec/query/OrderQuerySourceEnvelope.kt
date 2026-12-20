package com.exchange.core.api.trading.infrastructure.codec.query

data class OrderQuerySourceEnvelope(
    val correlationId: Long,
    val command: OrderQuerySourceCommand,
)
