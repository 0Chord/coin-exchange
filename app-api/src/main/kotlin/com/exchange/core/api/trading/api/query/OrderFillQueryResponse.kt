package com.exchange.core.api.trading.api.query

import com.exchange.core.api.trading.application.model.fill.OrderChargedFee
import com.exchange.core.api.trading.application.model.fill.OrderFill
import com.exchange.core.api.trading.application.model.fill.OrderFillCursor

data class OrderFillQueryResponse(
    val code: String,
    val orderId: String?,
    val marketId: String?,
    val fills: List<OrderFill>?,
    val nextCursor: OrderFillCursor?,
    val coveredAdmissionSequence: Long?,
    val settledFeeTotal: OrderChargedFee?,
)
