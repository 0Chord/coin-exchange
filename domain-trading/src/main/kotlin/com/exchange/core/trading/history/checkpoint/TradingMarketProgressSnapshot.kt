package com.exchange.core.trading.history.checkpoint

import com.exchange.core.common.MarketId

data class TradingMarketProgressSnapshot(
    val marketId: MarketId,
    val lastAssigned: Long,
    val executedThrough: Long,
    val pendingAdmissionSequences: List<Long>,
)
