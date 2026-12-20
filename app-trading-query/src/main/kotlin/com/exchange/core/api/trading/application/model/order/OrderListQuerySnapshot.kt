package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.OrderQueryProgress

data class OrderListQuerySnapshot(
    val progress: OrderQueryProgress?,
    val orders: List<OrderQueryRecord>,
)
