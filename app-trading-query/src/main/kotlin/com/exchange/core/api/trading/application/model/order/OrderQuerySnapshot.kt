package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.OrderQueryProgress

data class OrderQuerySnapshot(
    val progress: OrderQueryProgress?,
    val record: OrderQueryRecord?,
)
