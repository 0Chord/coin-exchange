package com.exchange.core.api.marketdata.application.model

import com.exchange.core.api.trading.application.model.requireOrderQueryText
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketDefinition
import com.fasterxml.jackson.annotation.JsonInclude

data class PublicMarket(
    val marketId: String,
    val baseAssetId: String,
    val quoteAssetId: String,
    val baseAssetScale: Int,
    val quoteAssetScale: Int,
    val priceTick: String,
    val quantityStep: String,
    val marketOrderEnabled: Boolean,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val orderRules: PublicOrderRules? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val rules: PublicMarketRules? = null,
) {
    init {
        requireOrderQueryText(marketId)
        requireOrderQueryText(baseAssetId)
        requireOrderQueryText(quoteAssetId)
        require(baseAssetId != quoteAssetId)
        require(baseAssetScale in 0..18 && quoteAssetScale in 0..18)
        requirePositiveInteger(priceTick)
        requirePositiveInteger(quantityStep)
        require(orderRules == null || rules == null)
        rules?.validate(this)
        if (orderRules != null) {
            val market =
                MarketDefinition(
                    MarketId(marketId),
                    AssetId(baseAssetId),
                    AssetId(quoteAssetId),
                    baseAssetScale,
                    priceTick.toLong(),
                    quantityStep.toLong(),
                    rules = orderRules.toRules(AssetId(quoteAssetId), quoteAssetScale),
                )
            require(orderRules == PublicOrderRules.from(market)) { "마켓의 호가 구간 또는 주문 금액 한도가 다릅니다" }
        }
    }
}
