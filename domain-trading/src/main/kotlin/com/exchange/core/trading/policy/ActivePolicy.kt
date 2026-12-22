package com.exchange.core.trading.policy

import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class ActivePolicy(
    val release: TradingPolicyRelease,
    val members: Map<UserId, PolicyMember>,
    private val manifest: TradingClusterManifest,
) {
    val hash = PolicyCodec.hash(PolicyCodec.encodeRelease(release))
    private val assets = release.assets.associateBy { it.assetId }
    private val markets = release.markets.associateBy { it.marketId }
    private val definitions =
        markets.mapValues { (_, market) ->
            market.limits.associateWith { PolicyValidation.definition(market, it, assets.getValue(market.baseAssetId).scale) }
        }

    init {
        require(release.version > 0 && release.configurationVersion == manifest.configurationVersion)
        require(markets.size == manifest.markets.size)
        require(members.size <= minOf(manifest.limits.maxAccounts, 4_096))
        val tierIds = release.tiers.mapTo(mutableSetOf()) { it.tierId }
        require(members.values.all { it.revision > 0 && (it.tierId == null || it.tierId in tierIds) })
        for ((market, _, _) in manifest.markets) {
            val policy = requireNotNull(markets[market.marketId])
            require(market.baseAssetId == policy.baseAssetId && market.quoteAssetId == policy.quoteAssetId)
            require(assets.getValue(market.baseAssetId).scale == market.baseAssetScale)
            require(assets.getValue(market.quoteAssetId).scale == manifest.assetScales[market.quoteAssetId])
            require(market.quantityStep == policy.executionStep)
        }
    }

    fun validateStamp(
        marketId: MarketId,
        user: UserId,
        stamp: PolicyStamp,
    ) {
        require(manifest.supportsCommandVersion(marketId, stamp.configurationVersion))
        if (stamp.configurationVersion == release.configurationVersion) require(stamp.configurationHash == release.configurationHash)
        require(stamp.policyVersion <= release.version)
        if (stamp.policyVersion == release.version) {
            require(stamp.configurationVersion == release.configurationVersion && stamp.releaseHash == hash)
        }
        val current = markets.getValue(marketId)
        require(stamp.marketRevision <= current.marketRevision)
        if (stamp.marketRevision == current.marketRevision) {
            require(stamp.scheduleId == current.scheduleId)
            if (!stamp.assigned) require(stamp.tierId == release.defaultTierId)
        } else {
            require(stamp.policyVersion < current.marketRevision)
        }
        val member = members[user]
        val revision = member?.revision ?: 0L
        require(stamp.memberRevision <= revision)
        if (revision == stamp.memberRevision) {
            require(stamp.assigned == (member?.tierId != null))
            if (stamp.assigned) require(stamp.tierId == member?.tierId)
        }
    }

    fun validateApproval(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ) {
        val stamp = requireNotNull(context.stamp)
        validateStamp(order.marketId, order.userId, stamp)
        val current = markets.getValue(order.marketId)
        if (stamp.marketRevision != current.marketRevision) return
        require(isOpen(current))
        val limit =
            current.limits.singleOrNull {
                it.side == order.side && it.orderType == order.orderType && order.timeInForce in it.allowed
            }
        require(context.market == definitions.getValue(order.marketId)[requireNotNull(limit)])
        require(context.feePolicySnapshot.scheduleVersion == current.scheduleVersion)
        require(context.feePolicySnapshot.feeRates == current.rates[stamp.tierId])
    }

    private fun isOpen(market: PolicyMarket) =
        market.status == PolicyMarketStatus.OPEN &&
            assets.getValue(market.baseAssetId).enabled && assets.getValue(market.quoteAssetId).enabled

    fun preparing(intent: OrderIntent): Boolean = markets.getValue(intent.marketId).status == PolicyMarketStatus.PREPARING

    fun resolve(
        user: UserId,
        intent: OrderIntent,
        ordinal: Int,
    ): PolicySelection? {
        val market = markets.getValue(intent.marketId)
        val member = members[user]
        val revision = member?.revision ?: 0L
        if (intent.expectedMarketRevision != market.marketRevision || intent.expectedMemberRevision != revision) return null
        val tier = member?.tierId ?: release.defaultTierId
        val stamp =
            PolicyStamp(
                release.configurationVersion,
                release.version,
                market.marketRevision,
                revision,
                tier,
                member?.tierId != null,
                market.scheduleId,
                hash,
                release.configurationHash,
                blankHash,
            )
        val open = isOpen(market)
        val limit =
            market.limits.singleOrNull {
                it.orderType == intent.orderType && it.side == intent.side && intent.timeInForce in it.allowed
            } ?: return PolicySelection(stamp, open, null)
        val fees =
            TradingFeePolicySnapshot(
                FeeProductType.SPOT,
                FeeTier.of(tier),
                market.scheduleVersion,
                market.rates.getValue(tier),
            )
        val definition = definitions.getValue(market.marketId).getValue(limit)
        return PolicySelection(stamp, open, TradingMarketContext(definition, fees, ordinal, stamp))
    }

    private companion object {
        val blankHash = "0".repeat(64)
    }
}
