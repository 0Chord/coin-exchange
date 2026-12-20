package com.exchange.core.api.trading.infrastructure.aeron.market

import com.exchange.core.api.market.application.model.PolicyConfiguration
import com.exchange.core.api.market.application.port.PolicyConfigurationPlanner
import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyChange

internal class TradingConfigurationPlanner(
    private val boot: SplitTradingConfiguration,
    private val splitRemote: Boolean,
) : PolicyConfigurationPlanner {
    override fun maxMemberCount(): Int = minOf(super.maxMemberCount(), boot.topology.fundsManifest.limits.maxAccounts)

    override fun maxIdentifierBytes(): Int = boot.topology.fundsManifest.limits.maxIdentifierBytes

    fun next(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
    ): SplitTradingConfiguration {
        require(!splitRemote) { "외부 복원 보호는 단일 마켓만 지원합니다" }
        return PolicyExpansion.next(previous, change)
    }

    override fun plan(
        applied: List<TradingPolicyChange>,
        candidate: TradingPolicyChange?,
    ): PolicyConfiguration {
        val previous = applied.fold(boot, ::next)
        val target =
            if (candidate == null) {
                previous
            } else {
                val release = requireNotNull(candidate.release)
                val hash = PolicyExpansion.configurationHash(previous, release, candidate.addedMarkets)
                val planned = candidate.copy(release = release.copy(configurationHash = hash))
                val config = next(previous, planned)
                require(PolicyExpansion.install(previous, planned).payload.size <= PolicyFrame.PART_BYTES)
                require(PolicyExpansion.probe(previous, planned).payload.size <= PolicyFrame.PART_BYTES)
                config
            }
        val manifest = target.topology.fundsManifest
        return PolicyConfiguration(
            PolicyTopology.configurationBytes(manifest, target.topology.assignments),
            manifest.markets.associate { it.market.marketId to manifest.marketStreamVersion(it.market.marketId) },
        )
    }
}
