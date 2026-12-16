package com.exchange.core.api.trading.infrastructure.codec.bounded

data class BoundedCommandEnvelope(
    val correlationId: Long,
    val command: BoundedTradingCommand,
)
