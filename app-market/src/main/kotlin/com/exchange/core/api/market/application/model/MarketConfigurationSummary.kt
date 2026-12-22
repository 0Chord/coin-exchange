package com.exchange.core.api.market.application.model

import java.time.Instant

data class MarketConfigurationSummary(
    val configVersion: Long,
    val sha256: String,
    val createdAt: Instant,
)
