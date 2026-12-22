package com.exchange.core.api.marketdata.application.model

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.fasterxml.jackson.annotation.JsonInclude

data class PublicMarketRules(
    val marketRevision: String,
    val status: String,
    val assetsEnabled: Boolean,
    val entryStep: String,
    val priceBands: List<PublicPriceBand>,
    val limits: List<PublicOrderLimit>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val marketOrderProtectionBps: Int? = null,
) {
    internal fun validate(market: PublicMarket) {
        requirePositiveInteger(marketRevision)
        requirePositiveInteger(entryStep)
        PolicyMarketStatus.valueOf(status)
        require(limits.isNotEmpty() && limits.distinctBy { it.orderType to it.side }.size == limits.size)
        require(market.marketOrderEnabled == limits.any { it.orderType == "MARKET" })
        require(market.marketOrderEnabled == (marketOrderProtectionBps != null))
        val bands =
            priceBands.map {
                requirePositiveInteger(it.fromInclusive)
                requirePositiveInteger(it.tick)
                PriceTickBand(it.fromInclusive.toLong(), it.tick.toLong())
            }
        for (limit in limits) {
            val definition =
                MarketDefinition(
                    MarketId(market.marketId),
                    AssetId(market.baseAssetId),
                    AssetId(market.quoteAssetId),
                    market.baseAssetScale,
                    market.priceTick.toLong(),
                    market.quantityStep.toLong(),
                    marketOrderProtectionBps,
                    entryStep = entryStep.toLong(),
                    rules = OrderRules(bands, limit.minimumAmount?.toLong(), limit.maximumAmount?.toLong()),
                )
            require(definition.priceBands() == bands)
        }
    }
}
