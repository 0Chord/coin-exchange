package com.exchange.core.api.market.application.model

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketCatalog

/** 입력 목록을 복사하고 변경 가능한 뷰를 노출하지 않는다. 같은 ID의 중복도 덮어쓰지 않는다. */
class MarketRegistry(
    contexts: Collection<ConfiguredMarket>,
    val configurationVersion: Long? = null,
    val contentSha256: String? = null,
) {
    init {
        require(
            (configurationVersion == null && contentSha256 == null) ||
                (configurationVersion != null && configurationVersion > 0 && contentSha256?.matches(Regex("[0-9a-f]{64}")) == true),
        ) { "설정 버전과 내용 SHA-256은 함께 지정해야 합니다" }
    }

    private val catalog = MarketCatalog(contexts)

    val assetScales: Map<AssetId, Int> = catalog.assetScales

    operator fun get(marketId: MarketId): ConfiguredMarket? = catalog[marketId]

    fun all(): List<ConfiguredMarket> = catalog.markets

    fun single(): ConfiguredMarket = catalog.single()
}
