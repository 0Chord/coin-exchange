package com.exchange.core.trading.protocol

import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import java.util.Collections

class MatchingIntakeLimits(
    marketLimits: Map<MarketId, MarketMatchingIntakeLimits>,
    val maxResultEntries: Int = 4_096,
    val maxResultBytes: Long = 4L * 1_024 * 1_024,
    val maxActiveOrders: Int = 8_192,
    val maxActiveBytes: Long = 4L * 1_024 * 1_024,
    val maxSingleResultBytes: Long = 1L * 1_024 * 1_024,
    val maxResultEvents: Int = 1_024,
    val maxCandidateEvents: Int = 1_024,
) {
    val marketLimits: Map<MarketId, MarketMatchingIntakeLimits> = Collections.unmodifiableMap(LinkedHashMap(marketLimits))

    init {
        require(this.marketLimits.isNotEmpty())
        require(maxResultEntries > 0 && maxResultBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
        require(maxSingleResultBytes > 0 && maxResultEvents in 1..1_000_000 && maxCandidateEvents in maxResultEvents..1_000_000)
    }

    override fun equals(other: Any?): Boolean =
        other is MatchingIntakeLimits && marketLimits == other.marketLimits && maxResultEntries == other.maxResultEntries &&
            maxResultBytes == other.maxResultBytes && maxActiveOrders == other.maxActiveOrders && maxActiveBytes == other.maxActiveBytes &&
            maxSingleResultBytes == other.maxSingleResultBytes && maxResultEvents == other.maxResultEvents &&
            maxCandidateEvents == other.maxCandidateEvents

    override fun hashCode(): Int =
        listOf(
            marketLimits,
            maxResultEntries,
            maxResultBytes,
            maxActiveOrders,
            maxActiveBytes,
            maxSingleResultBytes,
            maxResultEvents,
            maxCandidateEvents,
        ).hashCode()

    companion object {
        fun defaults(
            topology: TradingRoleTopology,
            declaration: TradingRoleDeclaration,
        ): MatchingIntakeLimits =
            MatchingIntakeLimits(
                topology.assignments.filter { it.matchingLineage == declaration.lineage }.associate {
                    it.marketId to
                        MarketMatchingIntakeLimits()
                },
            )
    }
}
