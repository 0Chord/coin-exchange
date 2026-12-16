package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryFreshness
import com.exchange.core.api.trading.application.model.OrderQueryProgress

data class OrderQueryResult(
    val code: OrderQueryCode,
    val progress: OrderQueryProgress? = null,
    val record: OrderQueryRecord? = null,
) {
    val freshness: OrderQueryFreshness? get() = progress?.freshness
}
