package com.exchange.core.api.trading.application.port

fun interface MarketCatalogPublicationGuard {
    fun publishCatalogIfCurrent(
        sourceIdentity: String,
        markets: Set<String>,
        assetScales: Map<String, Int>,
        publish: () -> Unit,
    )
}
