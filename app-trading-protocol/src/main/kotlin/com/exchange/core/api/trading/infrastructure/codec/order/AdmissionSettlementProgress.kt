package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.common.MarketId

data class AdmissionSettlementProgress(
    val marketId: MarketId,
    val settledThrough: Long,
)
