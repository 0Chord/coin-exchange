package com.exchange.core.api.trading.application.model.order

import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext

data class OrderPolicyEvidence(
    val stamp: PolicyStamp,
    val scheduleVersion: Long,
    val makerPpm: Long,
    val takerPpm: Long,
) {
    init {
        require(scheduleVersion > 0 && makerPpm in 0..1_000_000 && takerPpm in 0..1_000_000)
        require(stamp.configurationVersion > 0 && stamp.marketRevision in 1..stamp.policyVersion && stamp.memberRevision >= 0)
        require(stamp.tierId.isNotBlank() && stamp.scheduleId.isNotBlank())
        require(listOf(stamp.configurationHash, stamp.releaseHash, stamp.termsHash).all { it.matches(HASH) })
    }

    companion object {
        private val HASH = Regex("[0-9a-f]{64}")

        fun from(context: TradingMarketContext): OrderPolicyEvidence? {
            val stamp = context.stamp ?: return null
            val fees = context.feePolicySnapshot
            require(stamp.tierId == fees.feeTier.name)
            return OrderPolicyEvidence(
                stamp,
                fees.scheduleVersion,
                fees.feeRates.makerFeeRate.partsPerMillion,
                fees.feeRates.takerFeeRate.partsPerMillion,
            )
        }
    }
}
