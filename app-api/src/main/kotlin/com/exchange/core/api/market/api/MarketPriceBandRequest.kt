package com.exchange.core.api.market.api

import jakarta.validation.constraints.Positive

data class MarketPriceBandRequest(
    @field:Positive val fromInclusive: Long,
    @field:Positive val tick: Long,
)
