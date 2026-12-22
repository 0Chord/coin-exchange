package com.exchange.core.trading.request.inbox

data class EpochReceipt(
    val status: EpochStatus,
    val epoch: Long,
)
