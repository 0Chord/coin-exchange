package com.exchange.core.api.trading.api

data class BoundedTradingCancellationResponse(
    val status: String,
    val userId: String,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
    val marketId: String,
    val orderId: String,
    val cancelId: String?,
    val reason: String?,
    val appliedLogPosition: Long?,
    val protection: String,
)
