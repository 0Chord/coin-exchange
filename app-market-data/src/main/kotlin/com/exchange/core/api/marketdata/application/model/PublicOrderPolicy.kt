package com.exchange.core.api.marketdata.application.model

import com.exchange.core.market.MarketDefinition

/** 금액과 호가는 최소 단위의 정수 문자열로 공개한다. */
data class PublicOrderPolicy(
    val id: String,
    val minimumAmount: String,
    val maximumAmount: String,
    val priceBands: List<PublicPriceBand>,
) {
    companion object {
        internal fun from(market: MarketDefinition): PublicOrderPolicy? =
            market.orderPolicy?.let { policy ->
                PublicOrderPolicy(
                    id = policy.name,
                    minimumAmount = policy.minimumAmount.value.toString(),
                    maximumAmount = policy.maximumAmount.value.toString(),
                    priceBands = market.priceBands().map { PublicPriceBand(it.fromInclusive.toString(), it.tick.toString()) },
                )
            }
    }
}
