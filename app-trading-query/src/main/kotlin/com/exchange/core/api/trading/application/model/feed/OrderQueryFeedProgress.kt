package com.exchange.core.api.trading.application.model.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle

data class OrderQueryFeedProgress(
    val consumerId: String,
    val admissionThrough: Long,
    val matchingThrough: Map<String, Long>,
    val financialThrough: Map<String, Long>,
    val lifecycle: OrderQueryLifecycle,
    val appliedRevision: Long,
    val settlementThrough: Map<String, Long> = emptyMap(),
)
