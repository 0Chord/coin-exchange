package com.exchange.core.api.marketdata.application.model

import com.exchange.core.api.trading.application.model.requireOrderQueryText

data class PublicMarket(
    val marketId: String,
    val baseAssetId: String,
    val quoteAssetId: String,
    val baseAssetScale: Int,
    val quoteAssetScale: Int,
    val priceTick: String,
    val quantityStep: String,
    val marketOrderEnabled: Boolean,
) {
    init {
        requireOrderQueryText(marketId)
        requireOrderQueryText(baseAssetId)
        requireOrderQueryText(quoteAssetId)
        require(baseAssetId != quoteAssetId)
        require(baseAssetScale in 0..18 && quoteAssetScale in 0..18)
        requirePositiveInteger(priceTick)
        requirePositiveInteger(quantityStep)
    }
}
