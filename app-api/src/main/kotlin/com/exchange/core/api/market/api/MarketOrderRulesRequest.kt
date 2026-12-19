package com.exchange.core.api.market.api

import com.exchange.core.market.OrderRules
import jakarta.validation.Valid
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size

data class MarketOrderRulesRequest(
    @field:Positive val minimumAmount: Long,
    @field:Positive val maximumAmount: Long,
    @field:Valid @field:Size(min = 1, max = OrderRules.MAX_BANDS) val bands: List<MarketPriceBandRequest>,
)
