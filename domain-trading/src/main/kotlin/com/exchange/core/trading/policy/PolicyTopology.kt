package com.exchange.core.trading.policy

import com.exchange.core.common.AssetId
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingRoleTopology

object PolicyTopology {
    fun lineage(id: ClusterLineage): String = "${id.high}:${id.low}"

    fun assignments(
        manifest: TradingClusterManifest,
        assignments: List<TradingMarketAssignment>,
    ): List<PolicyAssignment> {
        val byMarket = TradingRoleTopology(manifest, assignments).assignments.associateBy { it.marketId }
        return manifest.markets.map {
            val assignment = byMarket.getValue(it.market.marketId)
            PolicyAssignment(assignment.marketId, it.ordinal, lineage(assignment.matchingLineage), assignment.ownershipEpoch)
        }
    }

    fun configurationHash(
        manifest: TradingClusterManifest,
        assignments: List<TradingMarketAssignment>,
    ): String = PolicyCodec.hash(configurationBytes(manifest, assignments))

    fun configurationBytes(
        manifest: TradingClusterManifest,
        assignments: List<TradingMarketAssignment>,
    ): ByteArray {
        val writer = PolicyWriter()
        with(writer) {
            text("trading-policy-topology-v1")
            text(lineage(manifest.lineage))
            text(manifest.algorithmId)
            digest(manifest.executionArtifactSha256)
            digest(manifest.schemaSha256)
            long(manifest.configurationVersion)
            val assigned = assignments(manifest, assignments)
            int(assigned.size)
            for ((index, context) in manifest.markets.withIndex()) {
                assignment(assigned[index])
                val market = context.market
                long(manifest.marketStreamVersion(market.marketId))
                text(market.baseAssetId.value)
                int(market.baseAssetScale)
                text(market.quoteAssetId.value)
                int(manifest.assetScales[market.quoteAssetId] ?: -1)
                long(market.quantityStep)
            }
            with(manifest.limits) {
                int(maxAccounts)
                int(channelsPerAccount)
                int(maxChannels)
                int(requestWindow)
                int(maxInboxEntries)
                long(maxInboxBytes)
                int(maxActiveOrders)
                int(maxPendingOrders)
                int(maxMarketActiveOrders)
                int(maxMarketPendingOrders)
                int(maxBalanceKeys)
                int(maxPreparations)
                long(maxPreparationBytes)
                int(maxMarkets)
                int(maxAssets)
                int(maxIdentifierBytes)
            }
        }
        return writer.bytes()
    }

    fun seed(
        manifest: TradingClusterManifest,
        assignments: List<TradingMarketAssignment>,
    ): TradingPolicyRelease {
        val assets = manifest.markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.distinct()
        val seed =
            TradingPolicyRelease(
                0,
                0,
                manifest.configurationVersion,
                configurationHash(manifest, assignments),
                "NORMAL",
                assets.map { PolicyAsset(it, scale(manifest, it), it.value, true) },
                listOf(PolicyTier("NORMAL", "Normal", true)),
                manifest.markets.map(::market),
            )
        PolicyValidation.validate(seed)
        return PolicyCodec.decodeRelease(PolicyCodec.encodeRelease(seed))
    }

    private fun scale(
        manifest: TradingClusterManifest,
        id: AssetId,
    ) = requireNotNull(manifest.assetScales[id]) { "verified asset scale required for $id" }

    private fun market(context: TradingMarketContext): PolicyMarket {
        val market = context.market
        val old = market.orderPolicy
        val limits =
            buildList {
                for (side in Side.entries) {
                    val min = old?.minimumAmount?.value
                    val max = old?.maximumAmount?.value
                    add(PolicyLimit(OrderType.LIMIT, side, min, max, TimeInForce.entries.toSet()))
                    if (market.supportsMarketOrders()) add(PolicyLimit(OrderType.MARKET, side, min, max, setOf(TimeInForce.IOC)))
                }
            }
        return PolicyMarket(
            market.marketId,
            market.baseAssetId,
            market.quoteAssetId,
            market.quantityStep,
            market.entryStep,
            market.marketOrderProtectionBps,
            PolicyMarketStatus.OPEN,
            0,
            old?.rawBands() ?: market.priceBands().ifEmpty { listOf(PriceTickBand(market.priceTick, market.priceTick)) },
            limits,
            "initial-${context.ordinal}",
            context.feePolicySnapshot.scheduleVersion,
            mapOf("NORMAL" to context.feePolicySnapshot.feeRates),
        )
    }
}
