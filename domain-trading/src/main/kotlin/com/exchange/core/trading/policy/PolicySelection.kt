package com.exchange.core.trading.policy

import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext

internal data class PolicySelection(
    val stamp: PolicyStamp,
    val open: Boolean,
    val context: TradingMarketContext?,
)
