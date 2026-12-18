package com.exchange.core.trading.request.topology

import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition

data class TradingMarketContext(
    val market: MarketDefinition,
    val feePolicySnapshot: TradingFeePolicySnapshot,
    val ordinal: Int,
    val stamp: PolicyStamp? = null,
) {
    fun accepts(other: TradingMarketContext): Boolean =
        if (other.stamp == null || stamp != null) {
            this == other
        } else {
            ordinal == other.ordinal && market.hasSameExecutionUnits(other.market) &&
                other.market.rules != null && other.feePolicySnapshot.feeTier.name == other.stamp.tierId
        }
}
