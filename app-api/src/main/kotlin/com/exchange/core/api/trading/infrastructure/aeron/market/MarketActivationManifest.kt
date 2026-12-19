package com.exchange.core.api.trading.infrastructure.aeron.market

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.common.AssetId
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits

/** 등록한 release로부터 기존 시장 순서를 보존한 다음 실행 manifest를 만든다. */
internal fun marketActivationManifest(
    previous: TradingClusterManifest,
    registered: MarketRegistry,
    limits: TradingResourceLimits = previous.limits,
    legacyAssetScales: Map<AssetId, Int> = emptyMap(),
): TradingClusterManifest {
    val version = requireNotNull(registered.configurationVersion) { "DB에 등록한 거래 구성이 필요합니다" }
    require(version > previous.configurationVersion) { "등록한 버전이 현재 거래 구성보다 앞서야 합니다" }
    for (market in previous.markets) {
        val definition = registered[market.market.marketId]
        require(
            definition != null && market.market == definition.market &&
                definition.feePolicySnapshot == market.feePolicySnapshot,
        ) {
            "기존 마켓의 거래 설정을 바꿀 수 없습니다"
        }
    }

    val existing = previous.markets.map { it.market.marketId }.toSet()
    val newMarkets = registered.all().filterNot { it.market.marketId in existing }
    require(newMarkets.isNotEmpty()) { "추가로 활성화할 마켓이 없습니다" }
    val firstOrdinal = Math.addExact(previous.markets.last().ordinal, 1)
    val nextMarkets =
        previous.markets +
            newMarkets.mapIndexed { index, context ->
                TradingMarketContext(context.market, context.feePolicySnapshot, Math.addExact(firstOrdinal, index))
            }
    val scopes = nextMarkets.map { it.market.marketId }.toSet()
    require(scopes.size <= limits.maxMarkets && registered.assetScales.size <= limits.maxAssets) { "마켓·자산 구성 한도를 초과합니다" }
    require(nextMarkets.all { it.market.quoteAssetId in registered.assetScales }) { "호가 자산의 소수 자릿수가 필요합니다" }
    val previousAssets = previous.markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.toSet()
    require(legacyAssetScales.keys.all { it in previousAssets }) { "현재 구성에 없는 자산의 기존 자릿수입니다" }
    require(legacyAssetScales.all { (asset, scale) -> (previous.assetScales[asset] ?: scale) == scale }) {
        "명시한 기존 자릿수가 현재 구성과 다릅니다"
    }
    val previousScales = legacyAssetScales + previous.assetScales
    require(previousAssets.all { it in previousScales }) { "기존 호가 자산의 자릿수를 명시해야 합니다" }
    require(previousScales.all { (asset, scale) -> registered.assetScales[asset] == scale }) { "기존 자산의 소수 자릿수가 다릅니다" }
    val next =
        TradingClusterManifest(
            lineage = previous.lineage,
            algorithmId = previous.algorithmId,
            executionArtifactSha256 = previous.executionArtifactSha256,
            schemaSha256 = previous.schemaSha256,
            configurationVersion = version,
            markets = nextMarkets,
            limits = limits,
            configurationMarkets = previous.configurationMarkets + (version to scopes),
            configuredAssetScales = registered.assetScales,
        )
    previous.requireAppendOnlySuccessor(next)
    return next
}
