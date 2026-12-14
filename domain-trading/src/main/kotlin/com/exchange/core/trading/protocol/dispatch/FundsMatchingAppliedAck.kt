package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.trading.request.topology.TradingMarketContext

data class FundsMatchingAppliedAck(
    val stream: FundsDispatchStream,
    val through: Long,
    val context: TradingMarketContext,
)
