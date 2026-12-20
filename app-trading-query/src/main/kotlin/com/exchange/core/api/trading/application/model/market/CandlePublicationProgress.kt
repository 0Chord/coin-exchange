package com.exchange.core.api.trading.application.model.market

import com.exchange.core.api.trading.application.model.OrderQueryCode

data class CandlePublicationProgress(
    val code: OrderQueryCode,
    val sourceThrough: Long? = null,
    val projectedThrough: Long? = null,
)
