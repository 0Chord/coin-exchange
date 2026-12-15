package com.exchange.core.trading.request

import com.exchange.core.common.UserId

data class RequestToken(
    val userId: UserId,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
) {
    @get:JvmSynthetic
    internal val userIdBytes: Int

    init {
        require(channel >= 0 && epoch > 0 && sequence > 0) { "invalid request token" }
        userIdBytes = tradingTextBytes(userId.value)
        require(userIdBytes in 1..MAX_TRADING_TEXT_BYTES && ':' !in userId.value)
    }
}
