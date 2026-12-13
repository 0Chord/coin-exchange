package com.exchange.core.matching.result

import com.exchange.core.common.MarketId

/** 종료 주문이 빠진 이력은 순번이 떨어져 있어도 되지만 같은 마켓의 구간이 겹칠 수 없다. */
internal class MatchingResultCheckpoint(
    lastEngineSequences: Map<MarketId, Long>,
) {
    val lastEngineSequences = lastEngineSequences.toMap()
    private val ranges = hashMapOf<MarketId, MutableList<MatchingCommandResult>>()

    init {
        require(this.lastEngineSequences.values.all { it > 0 }) { "checkpoint result sequences must be positive" }
    }

    fun add(result: MatchingCommandResult) {
        MatchingResultValidator.validateCompleteResult(result)
        val marketId = result.command.marketId
        require(result.lastEngineSequence <= (lastEngineSequences[marketId] ?: 0L)) {
            "checkpoint result exceeds market sequence"
        }
        ranges.getOrPut(marketId) { mutableListOf() }.add(result)
    }

    fun validateRanges() {
        for (marketResults in ranges.values) {
            marketResults.sortBy { it.firstEngineSequence }
            var previousEnd = 0L
            for (result in marketResults) {
                require(result.firstEngineSequence > previousEnd) { "checkpoint result sequence ranges overlap" }
                previousEnd = result.lastEngineSequence
            }
        }
    }
}
