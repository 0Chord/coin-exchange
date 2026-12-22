package com.exchange.core.api.order.application.model

data class BoundedTradingCancellation(
    val userId: String,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
    val expectedConfigurationVersion: Long,
    val marketId: String,
    val orderId: String,
)
