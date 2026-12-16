package com.exchange.core.api.trading.api.query

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryFreshness

internal data class OrderListResponse(
    val code: OrderQueryCode,
    val orders: List<OrderListItemResponse>?,
    val nextBeforeAdmissionSequence: Long?,
    val coveredAdmissionSequence: Long?,
    val freshness: OrderQueryFreshness?,
)
