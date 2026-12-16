package com.exchange.core.api.market.application.model

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import java.util.Collections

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

    private val byMarket: Map<MarketId, ConfiguredMarket> =
        buildMap {
            contexts.forEach { context ->
                val previous = put(context.market.marketId, context)
                require(previous == null) { "개발 마켓 ID를 중복 등록할 수 없습니다" }
            }
            require(isNotEmpty()) { "개발 마켓을 하나 이상 등록해야 합니다" }
        }

    init {
        val pairs = byMarket.values.map { it.market.baseAssetId to it.market.quoteAssetId }
        require(pairs.distinct().size == pairs.size) { "같은 거래쌍을 여러 마켓으로 등록할 수 없습니다" }
    }

    private val orderedContexts: List<ConfiguredMarket> =
        Collections.unmodifiableList(byMarket.values.sortedBy { it.market.marketId.value })

    val assetScales: Map<AssetId, Int> =
        buildMap {
            fun declare(
                asset: AssetId,
                scale: Int,
            ) {
                val previous = putIfAbsent(asset, scale)
                require(previous == null || previous == scale) { "자산별 소수 자릿수가 다릅니다" }
            }
            for (context in orderedContexts) {
                declare(context.market.baseAssetId, context.market.baseAssetScale)
                context.quoteAssetScale?.let { declare(context.market.quoteAssetId, it) }
            }
        }

    operator fun get(marketId: MarketId): ConfiguredMarket? = byMarket[marketId]

    /** 등록 순서나 locale에 영향받지 않는 전체 읽기다. 반환 목록도 변경할 수 없다. */
    fun all(): List<ConfiguredMarket> = orderedContexts

    /** 기존 단일 마켓 전용 접근. 다중 등록에서 임의의 기본 마켓을 선택하지 않는다. */
    fun single(): ConfiguredMarket {
        require(byMarket.size == 1) { "단일 마켓 실행에 여러 마켓을 사용할 수 없습니다" }
        return byMarket.values.single()
    }
}
