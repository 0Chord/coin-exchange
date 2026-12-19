package com.exchange.core.trading.protocol.capacity

import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.tradingTextBytes

/** 구간별 호가표가 하나라도 있으면 모든 마켓에 규칙 길이를 기록한다. */
internal object ManifestSnapshotSize {
    private const val CAPACITY = 3_072L
    private const val FIXED_HEADER_BYTES = 120L
    private const val MARKET_BYTES = 68L

    fun fits(manifest: TradingClusterManifest): Boolean {
        val hasPolicy = manifest.markets.any { it.market.rules.isConfigured }
        val hasHistory = hasPolicy || manifest.configurationMarkets.size > 1 || manifest.configuredAssetScales.isNotEmpty()
        val hasProtection = hasHistory || manifest.markets.any { it.market.marketOrderProtectionBps != null }
        val rowBytes = MARKET_BYTES + (if (hasProtection) Int.SIZE_BYTES else 0) + (if (hasPolicy) Int.SIZE_BYTES else 0)
        var bytes =
            FIXED_HEADER_BYTES + tradingTextBytes(manifest.algorithmId) +
                tradingTextBytes(manifest.executionArtifactSha256) + tradingTextBytes(manifest.schemaSha256)
        for ((market, fee) in manifest.markets) {
            if (market.rules.isConfigured) bytes += PolicyCodec.initialRuleSize(market.rules)
            bytes += rowBytes + tradingTextBytes(market.marketId.value) +
                tradingTextBytes(market.baseAssetId.value) + tradingTextBytes(market.quoteAssetId.value) +
                tradingTextBytes(fee.productType.name) + tradingTextBytes(fee.feeTier.name)
        }
        if (hasHistory) bytes += historyBytes(manifest)
        return bytes <= CAPACITY
    }

    private fun historyBytes(manifest: TradingClusterManifest): Long {
        var bytes = 8L
        for (ids in manifest.configurationMarkets.values) {
            bytes += 12
            for (id in ids) bytes += 4 + tradingTextBytes(id.value)
        }
        for (asset in manifest.configuredAssetScales.keys) bytes += 8 + tradingTextBytes(asset.value)
        return bytes
    }
}
