package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryTransport.Frame

internal data class FundsProgressQuery(
    val stream: SettlementStream,
    val epoch: Long,
    val expected: Long,
    val frame: Frame,
)
