package com.exchange.core.trading.request

import com.exchange.core.common.UserId

data class RequestToken(
    val userId: UserId,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
) {
    init {
        require(channel >= 0 && epoch > 0 && sequence > 0) { "invalid request token" }
        require(tradingTextBytes(userId.value) in 1..MAX_TRADING_TEXT_BYTES && ':' !in userId.value)
    }
}
