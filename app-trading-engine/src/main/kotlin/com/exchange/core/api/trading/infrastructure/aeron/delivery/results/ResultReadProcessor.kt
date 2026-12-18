package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultReadStatus

internal class ResultReadProcessor(
    private val limits: MatchingResultDeliveryLimits,
    private val acknowledgements: SettlementAcknowledgements,
    private val failStream: (SettlementStream, String) -> Unit,
) {
    fun apply(
        request: PendingResultRead,
        result: MatchingResultRead,
        now: Long,
    ) {
        val stream = request.stream
        if (result.fundsSettledThrough < 0 || result.resultIssued < 0 || result.fundsSettledThrough > result.resultIssued) {
            failStream(stream, "source result read has an invalid durable prefix")
            return
        }
        acknowledgements.confirm(stream, result.fundsSettledThrough, result.resultIssued)
        if (request.metadataThrough != null) {
            verifyIssuance(stream, result, request.metadataThrough)
            return
        }
        when (result.status) {
            MatchingResultReadStatus.PRUNED -> {
                if (request.from > result.fundsSettledThrough || result.entries.isNotEmpty() ||
                    result.nextSequence != after(result.fundsSettledThrough)
                ) {
                    failStream(stream, "source pruned result read has an invalid cursor")
                } else if (stream.gap != null) {
                    stream.needsProgress = true
                } else {
                    stream.cursor = after(stream.confirmed)
                }
            }

            MatchingResultReadStatus.BATCH -> {
                receiveBatch(stream, result, request.from, now)
            }

            MatchingResultReadStatus.BATCH_TOO_SMALL -> {
                failStream(stream, "result read byte limit cannot retain one source result: requiredBytes=${result.requiredBytes}")
            }

            else -> {
                failStream(stream, "source result query failed: ${result.status}")
            }
        }
    }

    private fun verifyIssuance(
        stream: SettlementStream,
        result: MatchingResultRead,
        through: Long,
    ) {
        if (result.status !in
            setOf(MatchingResultReadStatus.BATCH, MatchingResultReadStatus.PRUNED, MatchingResultReadStatus.BATCH_TOO_SMALL) ||
            result.entries.isNotEmpty()
        ) {
            failStream(stream, "source result metadata query failed: ${result.status}")
            return
        }
        val candidate = stream.pendingAck.takeIf { stream.needsIssuedRefresh }
        stream.needsIssuedRefresh = false
        if (candidate != null) {
            when {
                candidate.through <= stream.issued -> acknowledgements.acceptOrRefresh(stream, candidate)
                candidate.through > through -> stream.needsIssuedRefresh = true
                else -> failStream(stream, "funds result ACK exceeds current source result issuance")
            }
        }
    }

    private fun receiveBatch(
        stream: SettlementStream,
        result: MatchingResultRead,
        from: Long,
        now: Long,
    ) {
        var expected: Long? = from
        var bytes = 0L
        for (input in result.entries) {
            if (input.stream != stream.identity || !stream.context.accepts(input.input.context) || input.resultSequence != expected ||
                input.resultSequence > result.resultIssued
            ) {
                failStream(stream, "source result batch is not a continuous configured stream")
                return
            }
            bytes = Math.addExact(bytes, input.canonicalBytes)
            expected = after(input.resultSequence)
        }
        if (result.entries.size > limits.maxReadEntries || bytes > limits.maxReadBytes || result.nextSequence != expected) {
            failStream(stream, "source result read exceeded its bounds or cursor contract")
            return
        }
        stream.loadBatch(result, now, limits.busyMinDelayNs)
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
