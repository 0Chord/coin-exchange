package com.exchange.core.trading.request.topology

import com.exchange.core.common.MarketId
import java.util.Collections

/** 호출자가 선택한 역할의 자기 선언이다. 컬렉션을 바꿔 이미 검증한 배치를 변경할 수 없다. */
class TradingRoleDeclaration(
    val serviceRole: TradingServiceRole,
    val lineage: ClusterLineage,
    val configurationVersion: Long,
    markets: List<TradingMarketContext>,
    ownershipEpochs: Map<MarketId, Long>,
) {
    val markets: List<TradingMarketContext> = java.util.List.copyOf(markets)
    val ownershipEpochs: Map<MarketId, Long> = Collections.unmodifiableMap(LinkedHashMap(ownershipEpochs))

    init {
        require(configurationVersion > 0) { "configuration version must be positive" }
        require(this.ownershipEpochs.values.all { it > 0 }) { "ownership epochs must be positive" }
    }
}
