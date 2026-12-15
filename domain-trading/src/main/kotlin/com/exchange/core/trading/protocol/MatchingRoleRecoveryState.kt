package com.exchange.core.trading.protocol

import com.exchange.core.common.MarketId
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.trading.history.query.QueryFactsRecovery
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.execution.TradingLifecycle
import java.util.Collections

class MatchingRoleRecoveryState(
    val configuration: MatchingIntakeConfiguration,
    val lifecycle: TradingLifecycle,
    val matching: MatchingCheckpoint,
    active: List<FundsOrderDispatch>,
    streams: List<MatchingStreamRecovery>,
    val resultEntries: Int,
    val resultBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
    queryResults: Map<MarketId, QueryFactsRecovery<MatchingResultEnvelope>> = emptyMap(),
    val lastMatchingTimeEpochMillis: Long = 0L,
) {
    val queryResults: Map<MarketId, QueryFactsRecovery<MatchingResultEnvelope>> = Collections.unmodifiableMap(LinkedHashMap(queryResults))
    val active: List<FundsOrderDispatch> = java.util.List.copyOf(active)
    val streams: List<MatchingStreamRecovery> = java.util.List.copyOf(streams)
}
