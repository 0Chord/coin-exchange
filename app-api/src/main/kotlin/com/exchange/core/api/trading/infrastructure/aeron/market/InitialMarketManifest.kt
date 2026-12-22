package com.exchange.core.api.trading.infrastructure.aeron.market

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits

/** 새 거래 이력의 첫 구성에만 사용한다. 기존 이력을 재생할 때는 보관한 manifest를 그대로 사용한다. */
internal fun initialMarketManifest(
    registered: MarketRegistry,
    lineage: ClusterLineage,
    algorithmId: String,
    limits: TradingResourceLimits = TradingResourceLimits(),
): TradingClusterManifest {
    val version = requireNotNull(registered.configurationVersion) { "DB에 등록한 거래 구성이 필요합니다" }
    val contexts =
        registered.all().mapIndexed { ordinal, listing ->
            require(listing.market.quoteAssetId in registered.assetScales) { "호가 자산의 소수 자릿수가 필요합니다" }
            TradingMarketContext(listing.market, listing.feePolicySnapshot, ordinal)
        }
    require(contexts.size <= limits.maxMarkets && registered.assetScales.size <= limits.maxAssets) { "마켓·자산 구성 한도를 초과합니다" }
    return TradingClusterManifest(
        lineage = lineage,
        algorithmId = algorithmId,
        executionArtifactSha256 = BoundedExecutionIdentity.artifactSha256,
        schemaSha256 = BoundedExecutionIdentity.schemaSha256,
        configurationVersion = version,
        markets = contexts,
        limits = limits,
        configuredAssetScales = registered.assetScales,
    )
}
