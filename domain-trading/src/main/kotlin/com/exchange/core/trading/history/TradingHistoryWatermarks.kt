package com.exchange.core.trading.history

import com.exchange.core.common.MarketId

/** 종료된 주문과 빈 주문장까지 포함한 이력 전체의 최대 순번이다. */
data class TradingHistoryWatermarks(
    val lastAdmissionSequence: Long,
    val lastEngineSequences: Map<MarketId, Long>,
)
