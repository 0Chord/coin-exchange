package com.exchange.core.trading.request

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId

/** 취소는 대상 승인만 지정한다. 잔량과 반환액은 클라이언트가 정하지 않는다. */
data class CancelIntent(
    val marketId: MarketId,
    val targetOrderId: OrderId,
    val expectedConfigurationVersion: Long,
) {
    init {
        require(expectedConfigurationVersion > 0)
        require(tradingTextBytes(marketId.value) in 1..MAX_TRADING_TEXT_BYTES)
        require(tradingTextBytes(targetOrderId.value) in 1..MAX_TRADING_TEXT_BYTES)
    }
}
