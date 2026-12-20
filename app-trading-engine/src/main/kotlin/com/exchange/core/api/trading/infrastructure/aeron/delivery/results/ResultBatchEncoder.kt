package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand

internal class ResultBatchEncoder(
    private val configuration: SplitTradingConfiguration,
    private val transport: MatchingResultDeliveryTransport,
) {
    fun prepare(
        remainingBytes: Long,
        stream: SettlementStream,
        now: Long,
        available: Int,
    ): PreparedResultBatch? {
        val byteLimit = minOf(remainingBytes, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES.toLong())
        val batchLimit =
            if (configuration.compactResultBatchEnabled) {
                SplitResultDeliveryCodec.MAX_COMPACT_BATCH_ENTRIES
            } else {
                SplitResultDeliveryCodec.MAX_BATCH_ENTRIES
            }
        val maxEntries = if (configuration.transferBatchEnabled) minOf(available, batchLimit) else 1
        val end = minOf(stream.batch.size, stream.batchIndex + maxEntries)
        var next = stream.batchIndex
        var size = 0L
        while (next < end) {
            val result = stream.batch[next]
            val maximum =
                SplitResultDeliveryCodec.maximumResultFrameBytes(
                    result.canonicalBytes,
                    maxOf(1, result.eventCount),
                    configuration.inputContractVersion,
                )
            if (maximum > byteLimit - size) break
            size += maximum
            next++
        }
        if (next == stream.batchIndex) return null

        if (configuration.compactResultBatchEnabled) {
            for (count in listOf(SplitResultDeliveryCodec.MAX_COMPACT_BATCH_ENTRIES, SplitResultDeliveryCodec.MAX_BATCH_ENTRIES)) {
                if (next - stream.batchIndex < count) continue
                val batch = stream.batch.subList(stream.batchIndex, stream.batchIndex + count)
                val frame = transport.newCompactFrame(batch, byteLimit.toInt(), now) ?: continue
                return PreparedResultBatch(stream, count, frame)
            }
        }

        val standardEnd = minOf(next, stream.batchIndex + SplitResultDeliveryCodec.MAX_BATCH_ENTRIES)
        val results = stream.batch.subList(stream.batchIndex, standardEnd)
        if (configuration.compactGtcResult32Enabled && results.size == SplitResultDeliveryCodec.COMPACT_GTC_32_ENTRIES) {
            val frame = transport.newCompactFrame(results, byteLimit.toInt(), now)
            if (frame != null) return PreparedResultBatch(stream, results.size, frame)
        }
        val command =
            if (results.size == 1) SplitResultDeliveryCommand.Apply(results.single()) else SplitResultDeliveryCommand.ApplyBatch(results)
        val frame = transport.newFrame(command, now)
        check(frame.bytes.size <= byteLimit) { "result frame exceeds the reserved byte budget" }
        return PreparedResultBatch(stream, results.size, frame)
    }
}
