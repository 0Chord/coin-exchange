package com.exchange.core.api.trading.infrastructure.codec.result

data class SplitResultDeliveryEnvelope(
    val correlationId: Long,
    val command: SplitResultDeliveryCommand,
)
