package com.exchange.core.matching.result

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.matching.command.SubmitOrderCommand

/** 종료 주문이 빠진 이력은 순번이 떨어져 있어도 되지만 같은 마켓의 구간이 겹칠 수 없다. */
internal class MatchingResultCheckpoint(
    lastEngineSequences: Map<MarketId, Long>,
    results: List<MatchingCommandResult>,
) {
    val lastEngineSequences = lastEngineSequences.toMap()
    val results: List<MatchingCommandResult>

    init {
        require(this.lastEngineSequences.values.all { it > 0 }) { "checkpoint result sequences must be positive" }
        this.results = results.toList()
        validateResults()
    }

    private fun validateResults() {
        val commandIds = hashMapOf<MarketId, MutableSet<String>>()
        val orderIds = hashMapOf<MarketId, MutableSet<OrderId>>()
        val ranges = hashMapOf<MarketId, MutableList<MatchingCommandResult>>()
        for (result in results) {
            MatchingResultValidator.validateCompleteResult(result)
            val command = result.command
            val marketId = command.marketId
            require(result.lastEngineSequence <= (lastEngineSequences[marketId] ?: 0L)) {
                "checkpoint result exceeds market sequence"
            }
            require(commandIds.getOrPut(marketId) { hashSetOf() }.add(result.commandId)) { "duplicate checkpoint result" }
            require(command is SubmitOrderCommand && orderIds.getOrPut(marketId) { hashSetOf() }.add(command.orderId)) {
                "checkpoint must contain distinct active submit results"
            }
            ranges.getOrPut(marketId) { mutableListOf() }.add(result)
        }
        for (marketResults in ranges.values) validateRanges(marketResults)
    }

    private fun validateRanges(marketResults: MutableList<MatchingCommandResult>) {
        marketResults.sortBy { it.firstEngineSequence }
        var previousEnd = 0L
        for (result in marketResults) {
            require(result.firstEngineSequence > previousEnd) { "checkpoint result sequence ranges overlap" }
            previousEnd = result.lastEngineSequence
        }
    }
}
