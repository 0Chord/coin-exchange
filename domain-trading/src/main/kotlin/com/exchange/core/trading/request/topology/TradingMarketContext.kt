package com.exchange.core.trading.request.topology

import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition

data class TradingMarketContext(
    val market: MarketDefinition,
    val feePolicySnapshot: TradingFeePolicySnapshot,
    val ordinal: Int,
    val stamp: PolicyStamp? = null,
) {
    fun hasSamePolicy(other: TradingMarketContext): Boolean {
        if (this === other) return true
        if (ordinal != other.ordinal || market != other.market || feePolicySnapshot != other.feePolicySnapshot) return false
        if (stamp == null || other.stamp == null) return stamp === other.stamp
        return stamp.hasSamePolicy(other.stamp)
    }

    fun accepts(other: TradingMarketContext): Boolean =
        if (other.stamp == null || stamp != null) {
            this == other
        } else {
            ordinal == other.ordinal && market.hasSameExecutionUnits(other.market) &&
                other.market.rules.isPublished && other.feePolicySnapshot.feeTier.name == other.stamp.tierId
        }
}
