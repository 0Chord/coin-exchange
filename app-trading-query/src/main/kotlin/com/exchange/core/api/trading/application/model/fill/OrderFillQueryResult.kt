package com.exchange.core.api.trading.application.model.fill

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryProgress

data class OrderFillQueryResult(
    val code: OrderQueryCode,
    val progress: OrderQueryProgress? = null,
    val fills: List<OrderFill> = emptyList(),
    val nextCursor: OrderFillCursor? = null,
    val settledFeeTotal: OrderChargedFee? = null,
)
