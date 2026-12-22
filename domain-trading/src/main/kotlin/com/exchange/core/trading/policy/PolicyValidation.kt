package com.exchange.core.trading.policy

import com.exchange.core.common.AssetId
import com.exchange.core.fee.FeeTier
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce

object PolicyValidation {
    fun validate(release: TradingPolicyRelease) {
        require((release.version == 0L && release.parentVersion == 0L) || release.parentVersion in 0 until release.version)
        require(release.configurationVersion > 0)
        require(release.assets.size in 2..512 && release.markets.size in 1..128 && release.tiers.size in 1..128)
        require(release.markets.distinctBy { it.baseAssetId to it.quoteAssetId }.size == release.markets.size)
        val assets = release.assets.associateBy { it.assetId }
        for (asset in release.assets) {
            require(asset.scale in 0..18)
            validText(asset.assetId.value)
            validText(asset.displayName)
        }
        val tiers = release.tiers.mapTo(mutableSetOf()) { FeeTier.of(it.tierId).name }
        require(release.tiers.any { it.tierId == release.defaultTierId && it.assignable })
        release.tiers.forEach { validText(it.displayName) }
        val schedules = release.markets.groupBy { it.scheduleId to it.scheduleVersion }
        require(schedules.values.all { grouped -> grouped.all { it.rates == grouped.first().rates } })
        for (market in release.markets) {
            require(market.marketRevision in (if (release.version == 0L) 0L else 1L)..release.version)
            require(market.rates.keys == tiers && market.scheduleVersion > 0)
            validateMarket(market, assets)
        }
        PolicyCodec.decodeRelease(PolicyCodec.encodeRelease(release))
    }

    fun revise(
        previous: TradingPolicyRelease,
        proposed: TradingPolicyRelease,
    ): TradingPolicyRelease {
        require(proposed.parentVersion == previous.version && proposed.version > previous.version)
        require(proposed.configurationVersion >= previous.configurationVersion)
        if (previous.configurationVersion ==
            proposed.configurationVersion
        ) {
            require(previous.configurationHash == proposed.configurationHash)
        }
        val old = previous.markets.associateBy { it.marketId }
        val assets = proposed.assets.associateBy { it.assetId }
        require(previous.assets.all { assets[it.assetId]?.scale == it.scale })
        require(proposed.markets.map { it.marketId }.containsAll(old.keys))
        val oldAssets = previous.assets.associateBy { it.assetId }
        val schedules = previous.markets.associateBy { it.scheduleId to it.scheduleVersion }
        val changed =
            proposed.markets.map { market ->
                val before = old[market.marketId]
                schedules[market.scheduleId to market.scheduleVersion]?.let {
                    require(
                        it.rates == market.rates,
                    ) { "fee schedule changed in place" }
                }
                if (before != null) {
                    require(before.baseAssetId == market.baseAssetId && before.quoteAssetId == market.quoteAssetId)
                    require(before.executionStep == market.executionStep) { "execution step cannot change" }
                    require(before.status != PolicyMarketStatus.RETIRED || market.status == PolicyMarketStatus.RETIRED)
                    if (before.status == PolicyMarketStatus.PREPARING) {
                        require(market.status == PolicyMarketStatus.PREPARING || market.status == PolicyMarketStatus.OPEN)
                    }
                    require(market.status != PolicyMarketStatus.PREPARING || before.status == PolicyMarketStatus.PREPARING)
                    require(
                        market.status != PolicyMarketStatus.RETIRED ||
                            before.status in setOf(PolicyMarketStatus.CANCEL_ONLY, PolicyMarketStatus.RETIRED),
                    )
                } else {
                    require(proposed.configurationVersion > previous.configurationVersion && market.status == PolicyMarketStatus.PREPARING)
                }
                val unchanged =
                    previous.version > 0 && before != null && previous.defaultTierId == proposed.defaultTierId &&
                        oldAssets[market.baseAssetId]?.enabled == assets[market.baseAssetId]?.enabled &&
                        oldAssets[market.quoteAssetId]?.enabled == assets[market.quoteAssetId]?.enabled &&
                        sameMarket(before, market)
                market.copy(marketRevision = if (unchanged) requireNotNull(before).marketRevision else proposed.version)
            }
        return proposed.copy(markets = changed).also(::validate)
    }

    private fun sameMarket(
        before: PolicyMarket,
        after: PolicyMarket,
    ): Boolean =
        before.copy(marketRevision = 0, limits = emptyList()) == after.copy(marketRevision = 0, limits = emptyList()) &&
            before.limits.toSet() == after.limits.toSet()

    private fun validateMarket(
        market: PolicyMarket,
        assets: Map<AssetId, PolicyAsset>,
    ) {
        validText(market.marketId.value)
        validText(market.scheduleId, 64)
        require(market.bands.size in 1..OrderRules.MAX_BANDS && market.limits.size in 1..4)
        require(market.limits.distinctBy { it.orderType to it.side }.size == market.limits.size)
        require(market.quoteAssetId in assets)
        val scale = requireNotNull(assets[market.baseAssetId]).scale
        require((market.marketOrderProtectionBps != null) == market.limits.any { it.orderType == OrderType.MARKET })
        for (limit in market.limits) {
            require(limit.allowed.isNotEmpty())
            if (limit.orderType == OrderType.MARKET) require(limit.allowed == setOf(TimeInForce.IOC))
            definition(market, limit, scale)
        }
    }

    internal fun definition(
        market: PolicyMarket,
        limit: PolicyLimit,
        scale: Int,
    ): MarketDefinition {
        val rules = OrderRules(market.bands, limit.minimumAmount, limit.maximumAmount)
        return MarketDefinition(
            market.marketId,
            market.baseAssetId,
            market.quoteAssetId,
            scale,
            rules.firstTick(scale, market.executionStep),
            market.executionStep,
            market.marketOrderProtectionBps,
            entryStep = market.entryStep,
            rules = rules,
        )
    }

    private fun validText(
        value: String,
        maximum: Int = PolicyCodec.MAX_TEXT_BYTES,
    ) {
        require(
            value.isNotBlank() && value.encodeToByteArray(throwOnInvalidSequence = true).size <= maximum && value.none(Char::isISOControl),
        )
    }
}
