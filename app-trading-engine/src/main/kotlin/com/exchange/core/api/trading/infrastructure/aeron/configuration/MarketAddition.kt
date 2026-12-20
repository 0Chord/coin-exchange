package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.io.DataInputStream
import java.io.DataOutputStream

/** 매칭 그룹의 빈 스트림을 만들 때 필요한 구조만 보낸다. 회원 정보와 전체 요율표는 자금 서비스에 남긴다. */
internal class MarketAddition(
    val context: TradingMarketContext,
    val quoteScale: Int,
    val assignment: TradingMarketAssignment,
) {
    fun write(out: DataOutputStream) {
        val market = context.market
        out.writeUTF(market.marketId.value)
        out.writeInt(context.ordinal)
        out.writeLong(assignment.matchingLineage.high)
        out.writeLong(assignment.matchingLineage.low)
        out.writeLong(assignment.ownershipEpoch)
        out.writeUTF(market.baseAssetId.value)
        out.writeInt(market.baseAssetScale)
        out.writeUTF(market.quoteAssetId.value)
        out.writeInt(quoteScale)
        out.writeLong(market.priceTick)
        out.writeLong(market.quantityStep)
        out.writeInt(market.marketOrderProtectionBps ?: -1)
        val fee = context.feePolicySnapshot
        out.writeLong(fee.scheduleVersion)
        out.writeLong(fee.feeRates.makerFeeRate.partsPerMillion)
        out.writeLong(fee.feeRates.takerFeeRate.partsPerMillion)
    }

    companion object {
        fun read(input: DataInputStream): MarketAddition {
            val id = MarketId(input.readUTF())
            val ordinal = input.readInt()
            val owner = ClusterLineage(input.readLong(), input.readLong())
            val assignment = TradingMarketAssignment(id, owner, input.readLong())
            val base = AssetId(input.readUTF())
            val scale = input.readInt()
            val quote = AssetId(input.readUTF())
            val quoteScale = input.readInt()
            val market =
                MarketDefinition(id, base, quote, scale, input.readLong(), input.readLong(), input.readInt().takeUnless { it == -1 })
            val version = input.readLong()
            val rates = MakerTakerFeeRates(FeeRate(input.readLong()), FeeRate(input.readLong()))
            val snapshot = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, version, rates)
            return MarketAddition(TradingMarketContext(market, snapshot, ordinal), quoteScale, assignment)
        }

        fun from(
            release: TradingPolicyRelease,
            assignments: List<PolicyAssignment>,
            owners: Set<ClusterLineage>,
        ): List<MarketAddition> {
            require(assignments.isNotEmpty())
            val assets = release.assets.associateBy { it.assetId }
            val markets = release.markets.associateBy { it.marketId }
            return assignments.sortedBy { it.ordinal }.map { target ->
                val rule = requireNotNull(markets[target.marketId])
                require(rule.status == PolicyMarketStatus.PREPARING)
                val scale = requireNotNull(assets[rule.baseAssetId]).scale
                val quoteScale = requireNotNull(assets[rule.quoteAssetId]).scale
                val tick = OrderRules(rule.bands, null, null).firstTick(scale, rule.executionStep)
                val market =
                    MarketDefinition(
                        rule.marketId,
                        rule.baseAssetId,
                        rule.quoteAssetId,
                        scale,
                        tick,
                        rule.executionStep,
                        rule.marketOrderProtectionBps,
                    )
                val fees =
                    TradingFeePolicySnapshot(
                        FeeProductType.SPOT,
                        FeeTier.NORMAL,
                        rule.scheduleVersion,
                        requireNotNull(rule.rates[release.defaultTierId]),
                    )
                val owner = requireNotNull(owners.singleOrNull { PolicyTopology.lineage(it) == target.matchingLineage })
                val assigned = TradingMarketAssignment(rule.marketId, owner, target.ownershipEpoch)
                MarketAddition(TradingMarketContext(market, fees, target.ordinal), quoteScale, assigned)
            }
        }
    }
}
