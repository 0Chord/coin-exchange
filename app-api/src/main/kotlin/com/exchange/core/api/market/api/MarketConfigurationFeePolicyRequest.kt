package com.exchange.core.api.market.api

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive

data class MarketConfigurationFeePolicyRequest(
    @field:Pattern(regexp = "SPOT") val productType: String,
    @field:Pattern(regexp = "NORMAL|VIP|VVIP|VVVIP") val feeTier: String,
    @field:Positive val scheduleVersion: Long,
    @field:Min(0) @field:Max(1_000_000) val makerPartsPerMillion: Long,
    @field:Min(0) @field:Max(1_000_000) val takerPartsPerMillion: Long,
)
