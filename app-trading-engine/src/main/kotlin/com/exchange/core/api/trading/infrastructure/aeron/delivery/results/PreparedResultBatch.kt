package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryTransport.Frame

internal data class PreparedResultBatch(
    val stream: SettlementStream,
    val entryCount: Int,
    val frame: Frame,
)
