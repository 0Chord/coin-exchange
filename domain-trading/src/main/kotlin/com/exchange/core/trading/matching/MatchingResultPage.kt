package com.exchange.core.trading.matching

import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultReadStatus

internal fun readResultPage(
    progress: MatchingProgress,
    fromSequence: Long,
    maxEntries: Int,
    maxBytes: Long,
    settled: Long,
    issued: Long,
): MatchingResultRead? {
    fun reply(
        status: MatchingResultReadStatus,
        rows: List<MatchingResultEnvelope> = emptyList(),
        required: Long = 0,
    ): MatchingResultRead {
        val cursor =
            when {
                rows.isNotEmpty() -> nextSequenceOrNull(rows.last().resultSequence)
                status == MatchingResultReadStatus.PRUNED -> nextSequenceOrNull(settled)
                status == MatchingResultReadStatus.BATCH || status == MatchingResultReadStatus.BATCH_TOO_SMALL -> fromSequence
                else -> null
            }
        return MatchingResultRead(status, rows, settled, issued, required, cursor)
    }
    if (fromSequence <= settled) return reply(MatchingResultReadStatus.PRUNED)
    if (fromSequence > issued) {
        return reply(
            if (fromSequence == nextSequenceOrNull(issued)) {
                MatchingResultReadStatus.BATCH
            } else {
                MatchingResultReadStatus.INVALID_QUERY
            },
        )
    }
    val rows = ArrayList<MatchingResultEnvelope>()
    var bytes = 0L
    var sequence: Long? = fromSequence
    while (sequence != null && sequence <= issued && rows.size < maxEntries) {
        val result = progress.resultAt(sequence) ?: return null
        val charge = result.canonicalBytes
        if (charge >
            maxBytes - bytes
        ) {
            return if (rows.isEmpty()) {
                reply(
                    MatchingResultReadStatus.BATCH_TOO_SMALL,
                    required = charge,
                )
            } else {
                reply(MatchingResultReadStatus.BATCH, rows)
            }
        }
        rows.add(result)
        bytes = Math.addExact(bytes, charge)
        sequence = nextSequenceOrNull(sequence)
    }
    return reply(MatchingResultReadStatus.BATCH, rows)
}
