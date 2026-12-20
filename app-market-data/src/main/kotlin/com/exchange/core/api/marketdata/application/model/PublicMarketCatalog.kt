package com.exchange.core.api.marketdata.application.model

import com.fasterxml.jackson.annotation.JsonInclude

data class PublicMarketCatalog(
    val configurationVersion: String,
    val markets: List<PublicMarket>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val policyVersion: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val publicHash: String? = null,
) {
    init {
        require((publicHash == null) == (policyVersion == null))
        policyVersion?.let(::requirePositiveInteger)
        require(publicHash == null || publicHash.matches(Regex("[0-9a-f]{64}")))
        require(markets.all { (it.rules == null) == (policyVersion == null) })
        requirePositiveInteger(configurationVersion)
        require(markets.isNotEmpty() && markets.zipWithNext().all { (left, right) -> left.marketId < right.marketId })
        val assetScales = mutableMapOf<String, Int>()
        for (market in markets) {
            requireScale(assetScales, market.baseAssetId, market.baseAssetScale)
            requireScale(assetScales, market.quoteAssetId, market.quoteAssetScale)
        }
    }

    fun contains(market: String): Boolean = markets.any { it.marketId == market }

    private fun requireScale(
        assetScales: MutableMap<String, Int>,
        asset: String,
        scale: Int,
    ) {
        val previous = assetScales.putIfAbsent(asset, scale)
        require(previous == null || previous == scale) { "inconsistent scale for $asset" }
    }
}

internal fun requirePositiveInteger(value: String) {
    val parsed = value.toLongOrNull()
    require(parsed != null && parsed > 0 && parsed.toString() == value)
}
