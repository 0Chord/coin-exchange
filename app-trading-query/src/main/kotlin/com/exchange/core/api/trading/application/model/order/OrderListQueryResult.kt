package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryProgress

data class OrderListQueryResult(
    val code: OrderQueryCode,
    val progress: OrderQueryProgress? = null,
    val orders: List<OrderQueryRecord>? = null,
    val nextBeforeAdmissionSequence: Long? = null,
)
