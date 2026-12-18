package com.exchange.core.trading.policy

data class TradingPolicyRelease(
    val version: Long,
    val parentVersion: Long,
    val configurationVersion: Long,
    val configurationHash: String,
    val defaultTierId: String,
    val assets: List<PolicyAsset>,
    val tiers: List<PolicyTier>,
    val markets: List<PolicyMarket>,
)
