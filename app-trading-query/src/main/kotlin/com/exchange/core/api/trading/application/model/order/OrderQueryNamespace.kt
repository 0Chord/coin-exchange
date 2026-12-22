package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.requireOrderQueryText
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import java.util.Collections

/** 한 funds lineage의 모든 지원 마켓이 같은 전역 접수 prefix를 공유한다. */
class OrderQueryNamespace(
    val fundsLineage: ClusterLineage,
    markets: Set<String>,
) {
    @Volatile
    var markets: Set<String> = Collections.unmodifiableSet(markets.toSet())
        private set

    @Volatile
    var followsMarketAdditions = false
        private set

    @Synchronized
    fun follow(manifest: TradingClusterManifest) {
        require(manifest.lineage == fundsLineage)
        val after = manifest.markets.map { it.market.marketId.value }.toSet()
        require(manifest.configurationMarkets.values.any { ids -> ids.map { it.value }.toSet() == markets })
        require(after.containsAll(markets))
        after.forEach(::requireOrderQueryText)
        followsMarketAdditions = true
        markets = Collections.unmodifiableSet(after)
    }

    init {
        require(this.markets.isNotEmpty()) { "query markets must not be empty" }
        this.markets.forEach(::requireOrderQueryText)
    }

    internal fun validateMarket(marketId: String) {
        requireOrderQueryText(marketId)
        require(marketId in markets) { "unsupported query market" }
    }

    fun requireRecord(record: OrderQueryRecord) {
        require(record.fundsLineage == fundsLineage && record.marketId in markets) { "record is outside the query namespace" }
    }
}
