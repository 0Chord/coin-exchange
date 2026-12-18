package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole

/** 새 스트림의 한도는 같은 담당의 최초 스트림과 같고 프로세스 전체 한도는 늘리지 않는다. */
internal class ExpandedTradingConfiguration(
    private val previous: SplitTradingConfiguration,
    additions: List<MarketAddition>,
) {
    private val manifest = previous.topology.fundsManifest
    private val version = Math.addExact(manifest.configurationVersion, 1)
    private val markets = manifest.markets + additions.map { it.context }
    private val owners = previous.matchingLimitsByLineage.keys
    private val topology: TradingRoleTopology

    init {
        require(previous.policyPublicKey != null && previous.archiveQueryEnabled && !previous.directResultReads)
        require(additions.isNotEmpty() && markets.size <= manifest.limits.maxMarkets && markets.size <= 128)
        require(additions.all { it.assignment.matchingLineage in owners })
        val scales = manifest.configuredAssetScales.toMutableMap()
        for ((index, next) in additions.withIndex()) {
            require(next.context.ordinal == Math.addExact(manifest.markets.last().ordinal, index + 1))
            val existing = scales.put(next.context.market.quoteAssetId, next.quoteScale)
            require(existing == null || existing == next.quoteScale)
        }
        val history = manifest.configurationMarkets + (version to markets.map { it.market.marketId }.toSet())
        val successor =
            TradingClusterManifest(
                manifest.lineage,
                manifest.algorithmId,
                manifest.executionArtifactSha256,
                manifest.schemaSha256,
                version,
                markets,
                manifest.limits,
                history,
                scales,
            )
        require(successor.assetScales.size <= manifest.limits.maxAssets)
        manifest.requireAppendOnlySuccessor(successor)
        topology = TradingRoleTopology(successor, previous.topology.assignments + additions.map { it.assignment })
    }

    fun build(): SplitTradingConfiguration =
        with(previous) {
            val declarations = matchingDeclarations.map(::updatedDeclaration)
            val selected = declarations.single { it.lineage == matchingLineage }
            val updated = owners.associateWith(::matchingLimitsFor)
            val next =
                SplitTradingConfiguration(
                    this@ExpandedTradingConfiguration.topology,
                    updatedDeclaration(fundsDeclaration),
                    selected,
                    updatedDispatchLimits(),
                    updated.getValue(matchingLineage),
                    resultLimits,
                    deliveryLimits,
                    resultDeliveryLimits,
                    inputContractVersion,
                    declarations,
                    updated,
                    queryRetention,
                    transferBatchEnabled,
                    archiveQueryEnabled,
                    resultBatchCompressionEnabled,
                    compactResultBatchEnabled,
                    directResultReads,
                    dispatchBatchCompressionEnabled,
                    compactMarketBatchesEnabled,
                    compactLimitDispatchEnabled,
                    compactGtcResult32Enabled,
                    compactGtcAdmission64Enabled,
                    previousConfiguration = previous,
                    policyPublicKey = policyPublicKey,
                )
            next.requireResultDeliveryCompatible()
            val bound = next.resultLimits.snapshotByteUpperBound(next.dispatchConfiguration)
            require(bound + PolicyCodec.MAX_SNAPSHOT_BYTES + 4 + HISTORY_BYTES <= FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES)
            require(next.matchingConfiguration.snapshotByteUpperBound + HISTORY_BYTES <= MatchingIntakeConfiguration.MAX_SNAPSHOT_BYTES)
            next
        }

    private fun updatedDeclaration(declaration: TradingRoleDeclaration): TradingRoleDeclaration {
        val own =
            topology.assignments
                .filter {
                    declaration.serviceRole == TradingServiceRole.FUNDS || it.matchingLineage == declaration.lineage
                }.associate { it.marketId to it.ownershipEpoch }
        return TradingRoleDeclaration(
            declaration.serviceRole,
            declaration.lineage,
            version,
            markets.filter { it.market.marketId in own },
            own,
        )
    }

    private fun updatedDispatchLimits(): FundsDispatchLimits {
        val before = previous.dispatchLimits
        val common =
            before.marketLimits.getValue(
                manifest.markets
                    .first()
                    .market.marketId,
            )
        return FundsDispatchLimits(
            markets.associate { it.market.marketId to (before.marketLimits[it.market.marketId] ?: common) },
            before.maxDispatchEntries,
            before.maxDispatchBytes,
            before.maxActiveOrders,
            before.maxActiveBytes,
        )
    }

    private fun matchingLimitsFor(owner: ClusterLineage): MatchingIntakeLimits {
        val before = previous.matchingLimitsByLineage.getValue(owner)
        val owned = topology.assignments.filter { it.matchingLineage == owner }
        val common = before.marketLimits.getValue(owned.first().marketId)
        return MatchingIntakeLimits(
            owned.associate { it.marketId to (before.marketLimits[it.marketId] ?: common) },
            before.maxResultEntries,
            before.maxResultBytes,
            before.maxActiveOrders,
            before.maxActiveBytes,
            before.maxSingleResultBytes,
            before.maxResultEvents,
            before.maxCandidateEvents,
        )
    }

    companion object {
        const val HISTORY_BYTES = 384 * 1024
    }
}
