package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.topology.TradingClusterManifest
import java.util.Collections

class FundsDispatchLimits(
    marketLimits: Map<MarketId, MarketFundsDispatchLimits>,
    val maxDispatchEntries: Int = 4_096,
    val maxDispatchBytes: Long = 8L * 1_024 * 1_024,
    val maxActiveOrders: Int = 8_192,
    val maxActiveBytes: Long = 8L * 1_024 * 1_024,
) {
    val marketLimits: Map<MarketId, MarketFundsDispatchLimits> = Collections.unmodifiableMap(LinkedHashMap(marketLimits))

    init {
        require(this.marketLimits.isNotEmpty())
        require(maxDispatchEntries > 0 && maxDispatchBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
    }

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchLimits && marketLimits == other.marketLimits && maxDispatchEntries == other.maxDispatchEntries &&
            maxDispatchBytes == other.maxDispatchBytes && maxActiveOrders == other.maxActiveOrders && maxActiveBytes == other.maxActiveBytes

    override fun hashCode(): Int = listOf(marketLimits, maxDispatchEntries, maxDispatchBytes, maxActiveOrders, maxActiveBytes).hashCode()

    companion object {
        fun defaults(manifest: TradingClusterManifest): FundsDispatchLimits =
            FundsDispatchLimits(
                manifest.markets.associate {
                    it.market.marketId to
                        MarketFundsDispatchLimits(
                            maxDispatchEntries = manifest.limits.maxMarketPendingOrders,
                            maxActiveOrders = manifest.limits.maxMarketActiveOrders,
                        )
                },
                maxDispatchEntries = manifest.limits.maxPendingOrders,
                maxActiveOrders = manifest.limits.maxActiveOrders,
            )
    }
}
