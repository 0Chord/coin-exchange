package com.exchange.core.api.marketdata.application.model

import com.exchange.core.api.trading.application.model.requireOrderQueryText
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderPolicy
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
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val orderPolicy: PublicOrderPolicy? = null,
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
        require(orderPolicy == null || rules == null)
        rules?.validate(this)
        // Redis에서 복원한 구간과 한도도 해당 정책의 적용 가능한 전체 표와 일치해야 한다.
        if (orderPolicy != null) {
            val policy = OrderPolicy.valueOf(orderPolicy.id)
            policy.requireQuoteScale(quoteAssetScale)
            val market =
                MarketDefinition(
                    MarketId(marketId),
                    AssetId(baseAssetId),
                    AssetId(quoteAssetId),
                    baseAssetScale,
                    priceTick.toLong(),
                    quantityStep.toLong(),
                    orderPolicy = policy,
                )
            require(orderPolicy == PublicOrderPolicy.from(market)) { "마켓의 호가 구간 또는 주문 금액 한도가 다릅니다" }
        }
    }
}
