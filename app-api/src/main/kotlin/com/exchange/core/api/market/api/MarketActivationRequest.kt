package com.exchange.core.api.market.api

import jakarta.validation.constraints.Pattern

data class MarketActivationRequest(
    @field:Pattern(regexp = "[0-9a-f]{64}") val sha256: String,
)
