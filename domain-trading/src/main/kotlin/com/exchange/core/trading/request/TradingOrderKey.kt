package com.exchange.core.trading.request

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId

internal data class TradingOrderKey(
    val marketId: MarketId,
    val orderId: OrderId,
)
