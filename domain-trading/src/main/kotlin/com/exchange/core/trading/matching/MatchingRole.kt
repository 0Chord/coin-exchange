package com.exchange.core.trading.matching

import com.exchange.core.common.MarketId
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.RestingOrderSnapshot
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.MatchingEvent
import java.util.Collections

/** 기존 엔진의 접근 범위를 고정 배치에 묶는다. 금융 상태나 새 매칭 알고리즘을 소유하지 않는다. */
class MatchingRole internal constructor(
    marketIds: Set<MarketId>,
) {
    val marketIds: Set<MarketId> = Collections.unmodifiableSet(LinkedHashSet(marketIds))
    private val engine = MatchingEngine()

    fun prepareSubmit(command: SubmitOrderCommand): SubmitOrderPlan {
        requireOwned(command.marketId)
        return engine.prepareSubmit(command)
    }

    fun apply(plan: SubmitOrderPlan): List<MatchingEvent> {
        requireOwned(plan.command.marketId)
        return engine.apply(plan)
    }

    fun restingOrders(marketId: MarketId): List<RestingOrderSnapshot> {
        requireOwned(marketId)
        return engine.restingOrders(marketId)
    }

    fun lastEngineSequence(marketId: MarketId): Long {
        requireOwned(marketId)
        return engine.lastEngineSequence(marketId)
    }

    fun activeCheckpoint(): MatchingCheckpoint = engine.activeCheckpoint()

    private fun requireOwned(marketId: MarketId) {
        require(marketId in marketIds) { "market is not assigned to this matching role" }
    }
}
