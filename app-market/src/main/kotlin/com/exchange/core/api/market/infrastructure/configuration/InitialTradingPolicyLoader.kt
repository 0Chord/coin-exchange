package com.exchange.core.api.market.infrastructure.configuration

import com.exchange.core.api.market.application.port.MarketConfigurationStore
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingRoleTopology

/** 엔진의 기동 버전과 일치하는 등록본으로만 최초 정책을 만든다. */
class InitialTradingPolicyLoader(
    private val store: MarketConfigurationStore,
) {
    fun load(topology: TradingRoleTopology): TradingPolicyRelease {
        val manifest = topology.fundsManifest
        val release = requireNotNull(store.find(manifest.configurationVersion)) { "최초 마켓 정책이 등록되지 않았습니다" }
        val registered = MarketConfigurationDocument.parse(release.document)
        require(registered.assetScales == manifest.assetScales) { "등록한 자산 단위와 엔진 구성이 다릅니다" }
        require(registered.all().size == manifest.markets.size) { "등록한 마켓 수와 엔진 구성이 다릅니다" }
        val markets =
            manifest.markets.map { context ->
                val listing = requireNotNull(registered[context.market.marketId]) { "등록한 마켓과 엔진 구성이 다릅니다" }
                TradingMarketContext(listing.market, listing.feePolicySnapshot, context.ordinal)
            }
        return PolicyTopology.seed(manifest, topology.assignments, markets)
    }
}
