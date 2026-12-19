package com.exchange.core.market

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import java.util.Collections

class MarketCatalog<T : ListedMarket>(
    listings: Collection<T>,
) {
    private val byMarket: Map<MarketId, T> =
        buildMap {
            for (listing in listings) {
                require(put(listing.market.marketId, listing) == null) { "개발 마켓 ID를 중복 등록할 수 없습니다" }
            }
            require(isNotEmpty()) { "개발 마켓을 하나 이상 등록해야 합니다" }
        }

    init {
        require(hasUniquePairs(byMarket.values.map { it.market })) { "같은 거래쌍을 여러 마켓으로 등록할 수 없습니다" }
    }

    val markets: List<T> = Collections.unmodifiableList(byMarket.values.sortedBy { it.market.marketId.value })

    val assetScales: Map<AssetId, Int> =
        buildMap {
            fun declare(
                asset: AssetId,
                scale: Int,
            ) {
                require(scale in 0..18)
                val previous = putIfAbsent(asset, scale)
                require(previous == null || previous == scale) { "자산별 소수 자릿수가 다릅니다" }
            }
            val requiredQuotes = markets.mapNotNull { it.market.rules.initial }.associateBy { it.assetId }
            for (listing in markets) {
                val market = listing.market
                val unit = market.rules.initial ?: requiredQuotes[market.quoteAssetId]
                if (unit != null) require(listing.quoteAssetScale == unit.scale) { "호가 자산과 주문 규칙의 소수 자릿수가 다릅니다" }
                declare(market.baseAssetId, market.baseAssetScale)
                listing.quoteAssetScale?.let { declare(market.quoteAssetId, it) }
            }
        }

    operator fun get(marketId: MarketId): T? = byMarket[marketId]

    fun single(): T {
        require(markets.size == 1) { "단일 마켓 실행에 여러 마켓을 사용할 수 없습니다" }
        return markets.single()
    }

    companion object {
        fun hasUniquePairs(markets: Collection<MarketDefinition>): Boolean {
            val pairs = markets.map { it.baseAssetId to it.quoteAssetId }
            return pairs.distinct().size == pairs.size
        }
    }
}
