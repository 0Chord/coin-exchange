package com.exchange.core.market

interface ListedMarket {
    val market: MarketDefinition
    val quoteAssetScale: Int?
}
