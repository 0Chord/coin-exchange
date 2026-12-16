package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class SettlementStream(
    val identity: MatchingResultStream,
    val context: TradingMarketContext,
) {
    var cursor: Long? = 1
    var issued = 0L
    var confirmed = 0L
    var epoch = 0L
    var retryAt: Long? = null
    var busyDelay = 0L
    var gap: Long? = null
    var needsProgress = false
    var failure: String? = null
    var batch: List<MatchingResultEnvelope> = emptyList()
    var batchIndex = 0
    var batchNext: Long? = null
    var emptyTailCursor: Long? = null

    var pendingAck: MatchingFundsSettledAck? = null
    var needsIssuedRefresh = false
    var ackCount = 0
    var ackSince = 0L

    fun loadBatch(
        result: MatchingResultRead,
        now: Long,
        retryDelay: Long,
    ) {
        batch =
            if (result.entries
                    .firstOrNull()
                    ?.resultSequence
                    ?.let { it <= confirmed } == true
            ) {
                result.entries.dropWhile { it.resultSequence <= confirmed }
            } else {
                result.entries
            }
        batchIndex = 0
        batchNext = result.nextSequence
        cursor =
            if (batch.isEmpty()) after(confirmed).let { maxCursor(it, result.nextSequence) } else cursor
        gap = null
        if (batch.isEmpty()) {
            retryAt = now + retryDelay
            emptyTailCursor = cursor
        } else {
            emptyTailCursor = null
            retryAt = null
        }
    }

    fun advanceBatch(entryCount: Int) {
        batchIndex += entryCount
        if (batchIndex == batch.size) {
            cursor = batchNext
            batch = emptyList()
            batchIndex = 0
        }
    }

    fun clearPendingAck() {
        pendingAck = null
        needsIssuedRefresh = false
        ackCount = 0
        ackSince = 0
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1

    private fun maxCursor(
        left: Long?,
        right: Long?,
    ): Long? = if (left == null || right == null) null else maxOf(left, right)
}
