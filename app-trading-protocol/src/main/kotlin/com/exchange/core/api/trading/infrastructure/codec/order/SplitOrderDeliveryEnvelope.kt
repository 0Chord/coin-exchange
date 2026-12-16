package com.exchange.core.api.trading.infrastructure.codec.order

data class SplitOrderDeliveryEnvelope(
    val correlationId: Long,
    val command: SplitOrderDeliveryCommand,
)
