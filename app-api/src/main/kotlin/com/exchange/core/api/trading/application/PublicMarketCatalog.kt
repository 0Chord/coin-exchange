package com.exchange.core.api.trading.application

/** 자금에서 적용을 확정하고 조회 원본이 준비된 마켓의 목록이다. */
internal interface PublicMarketCatalogSource {
    val enabled: Boolean get() = true

    fun read(): PublicMarketCatalog?

    fun publishIfCurrent(
        catalog: PublicMarketCatalog,
        publish: () -> Unit,
    )
}

internal data class PublicMarketCatalog(
    val configurationVersion: String,
    val markets: List<PublicMarket>,
) {
    init {
        requirePositiveInteger(configurationVersion)
        require(markets.isNotEmpty() && markets.zipWithNext().all { (left, right) -> left.marketId < right.marketId })
        val assetScales = mutableMapOf<String, Int>()
        for (market in markets) {
            assetScales.requireScale(market.baseAssetId, market.baseAssetScale)
            assetScales.requireScale(market.quoteAssetId, market.quoteAssetScale)
        }
    }

    fun contains(market: String): Boolean = markets.any { it.marketId == market }

    private fun MutableMap<String, Int>.requireScale(
        asset: String,
        scale: Int,
    ) {
        val previous = putIfAbsent(asset, scale)
        require(previous == null || previous == scale) { "inconsistent scale for $asset" }
    }
}

internal data class PublicMarket(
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

internal sealed interface PublicMarketCatalogRead {
    data class Ready(
        val catalog: PublicMarketCatalog,
    ) : PublicMarketCatalogRead

    data class Unavailable(
        val code: OrderQueryCode,
    ) : PublicMarketCatalogRead
}

internal enum class PublicMarketAccess { ACTIVE, UNKNOWN, CATALOG_UNAVAILABLE }

private fun requirePositiveInteger(value: String) {
    val parsed = value.toLongOrNull()
    require(parsed != null && parsed > 0 && parsed.toString() == value)
}
