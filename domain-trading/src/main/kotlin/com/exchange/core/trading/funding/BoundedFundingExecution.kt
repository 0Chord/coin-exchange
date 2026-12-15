package com.exchange.core.trading.funding

import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext

internal data class BoundedFundingExecution(
    val manifest: TradingClusterManifest,
    val context: TradingMarketContext,
    val live: TradingLiveOrderSnapshot,
)
