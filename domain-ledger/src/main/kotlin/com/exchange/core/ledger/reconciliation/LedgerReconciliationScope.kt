package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import java.util.Collections

/** 한 마켓의 두 자산을 검사한다. 잔고 자체는 마켓별로 나뉘지 않는다. */
data class LedgerReconciliationScope(
    val marketId: MarketId,
    val baseAssetId: AssetId,
    val quoteAssetId: AssetId,
) {
    init {
        require(baseAssetId != quoteAssetId) { "서로 다른 두 자산이 필요합니다" }
        require(listOf(marketId.value, baseAssetId.value, quoteAssetId.value).none { '*' in it }) {
            "검사 범위에 와일드카드를 사용할 수 없습니다"
        }
    }

    val assets: Set<AssetId> = Collections.unmodifiableSet(setOf(baseAssetId, quoteAssetId))
}
