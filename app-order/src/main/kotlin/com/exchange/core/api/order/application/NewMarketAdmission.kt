package com.exchange.core.api.order.application

import com.exchange.core.common.MarketId

/** 신규 마켓은 해당 버전의 첫 복구가 끝난 뒤 연다. 이후 조회 지연으로 이미 열린 마켓을 닫지는 않는다. */
class NewMarketAdmission(
    originalMarkets: Collection<MarketId>,
    configuredMarkets: Collection<MarketId>,
    private val version: Long,
    private val verifiedVersion: () -> Long?,
) {
    private val added = (configuredMarkets.toSet() - originalMarkets.toSet()).map { it.value }.toSet()

    @Volatile
    private var ready = false

    fun allows(marketId: String): Boolean {
        if (marketId !in added || ready) return true
        if (verifiedVersion() != version) return false
        ready = true
        return true
    }
}
