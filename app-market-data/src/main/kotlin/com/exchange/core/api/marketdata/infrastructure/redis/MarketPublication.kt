package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.model.PublicMarketAccess

internal data class MarketPublication(
    val access: PublicMarketAccess,
    val encoded: String?,
)
