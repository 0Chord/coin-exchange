package com.exchange.core.api.market.application.model

import java.time.Instant

data class MarketConfigurationRelease(
    val configVersion: Long,
    val sha256: String,
    val document: String,
    val createdAt: Instant,
)
