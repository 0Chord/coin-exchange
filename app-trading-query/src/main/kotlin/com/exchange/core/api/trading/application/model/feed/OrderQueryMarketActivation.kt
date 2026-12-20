package com.exchange.core.api.trading.application.model.feed

data class OrderQueryMarketActivation(
    val previousSourceIdentities: Set<String>,
    val requiredPreviousAssetScales: Set<String>,
    val assetScales: Map<String, Int>,
)
