package com.exchange.core.api.marketdata.application.model

import com.exchange.core.common.AssetId
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand

/** 금액과 호가는 최소 단위의 정수 문자열로 공개한다. */
data class PublicOrderRules(
    val minimumAmount: String,
    val maximumAmount: String,
    val priceBands: List<PublicPriceBand>,
) {
    internal fun toRules(
        quoteAsset: AssetId,
        scale: Int,
    ): OrderRules {
        requirePositiveInteger(minimumAmount)
        requirePositiveInteger(maximumAmount)
        val bands =
            priceBands.map {
                requirePositiveInteger(it.fromInclusive)
                requirePositiveInteger(it.tick)
                PriceTickBand(it.fromInclusive.toLong(), it.tick.toLong())
            }
        return OrderRules.initial(quoteAsset, scale, bands, minimumAmount.toLong(), maximumAmount.toLong())
    }

    companion object {
        internal fun from(market: MarketDefinition): PublicOrderRules? =
            market.rules.initial?.let {
                PublicOrderRules(
                    minimumAmount = requireNotNull(market.rules.minimumAmount).toString(),
                    maximumAmount = requireNotNull(market.rules.maximumAmount).toString(),
                    priceBands = market.priceBands().map { PublicPriceBand(it.fromInclusive.toString(), it.tick.toString()) },
                )
            }
    }
}
