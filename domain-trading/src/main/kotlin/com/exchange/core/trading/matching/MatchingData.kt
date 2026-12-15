package com.exchange.core.trading.matching

import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.trading.history.query.QueryFactRetention
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.ValidatedRestingOrders
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class MatchingData(
    configuration: MatchingIntakeConfiguration,
    ringCapacity: Int,
) {
    val engine = MatchingEngine()
    val markets = configuration.markets.associate { it.market.marketId to MatchingProgress(ringCapacity) }
    val active = ValidatedRestingOrders(configuration)
    val queryResults =
        configuration.queryRetention?.let {
            QueryFactRetention(
                it,
                true,
                { fact: MatchingResultEnvelope -> fact.stream.marketId },
                { fact -> fact.resultSequence },
                configuration::queryResultCharge,
            )
        }
    var resultEntries = 0
    var resultBytes = 0L
    var activeBytes = 0L
    var lastMatchingTimeEpochMillis = 0L

    fun observeTime(timestamp: Long): Long {
        lastMatchingTimeEpochMillis = maxOf(lastMatchingTimeEpochMillis, timestamp)
        return lastMatchingTimeEpochMillis
    }
}
