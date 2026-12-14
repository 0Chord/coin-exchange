package com.exchange.core.trading.request.inbox

data class AckReceipt(
    val status: AckStatus,
    val epoch: Long,
    val retiredThrough: Long,
)
