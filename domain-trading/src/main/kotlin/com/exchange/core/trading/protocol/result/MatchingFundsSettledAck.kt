package com.exchange.core.trading.protocol.result

import com.exchange.core.trading.request.topology.TradingMarketContext

data class MatchingFundsSettledAck(
    val stream: MatchingResultStream,
    val through: Long,
    val context: TradingMarketContext,
)
