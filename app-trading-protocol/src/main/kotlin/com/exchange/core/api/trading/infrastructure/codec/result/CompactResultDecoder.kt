package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultStream
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.COMPACT_GTC_32_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_COMPACT_BATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_COMPACT_BODY_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_MESSAGE_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.maximumResultFrameBytes
import com.exchange.core.order.OrderType
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class CompactResultDecoder(
    private val inputContractVersion: Int,
    private val fields: DispatchMapper,
    private val frames: ResultDeliveryFrame,
    private val mapper: ResultMapper,
    private val validation: CompactResultValidation,
) {
    fun readCompactBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        format: CompactResultFormat,
        independentSequences: Boolean,
    ): SplitResultDeliveryEnvelope {
        require(inputContractVersion == 2 && length in 1..MAX_COMPACT_BODY_BYTES)
        val input = CompactBatchInput(bytes, offset, length, frames)
        val correlationId = input.readUnsigned()
        val count = readCount(input, format)
        val minimumEvents = if (format == CompactResultFormat.MARKET) 2 else 1
        val firstSequence = input.readUnsigned()
        val firstEngine = input.readUnsigned()
        require(firstSequence in 1..Long.MAX_VALUE - (count - 1) && firstEngine <= Long.MAX_VALUE - minimumEvents * count)
        val stream = mapper.stream(input.message(SplitResultStream.parser(), SplitResultStream.getDescriptor()))
        val wireOriginCount = input.readUnsigned()
        require(wireOriginCount in (count + 1L)..(count * 2L))
        val originCount = wireOriginCount.toInt()
        val anchor = fields.dispatch(input.message(SplitDispatch.parser(), SplitDispatch.getDescriptor()))
        requireAnchor(anchor, firstSequence, format, independentSequences)
        val checks = validation.forBatch(format, stream, anchor)
        val origins = CompactOrderOrigins.read(input, format, anchor, originCount)
        val rows = CompactResultRows(input, origins, stream, format)
        val results = ArrayList<MatchingResultEnvelope>(count)
        var expandedBytes = HEADER_BYTES.toLong()
        var engineBefore = firstEngine
        repeat(count) { index ->
            val result = rows.read(firstSequence + index, anchor.dispatchSequence + index, engineBefore)
            checks.requireResult(result)
            expandedBytes += maximumResultFrameBytes(result.canonicalBytes, result.eventCount, inputContractVersion)
            require(expandedBytes <= MAX_MESSAGE_BYTES) { "expanded settlement batch exceeds frame limit" }
            results.add(result)
            engineBefore = result.engineSequenceAfter
        }
        rows.requireComplete()
        checks.complete(count)
        return SplitResultDeliveryEnvelope(correlationId, SplitResultDeliveryCommand.ApplyBatch(results))
    }

    private fun readCount(
        input: CompactBatchInput,
        format: CompactResultFormat,
    ): Int {
        val wireCount = input.readUnsigned()
        if (format.gtc32) {
            require(wireCount == COMPACT_GTC_32_ENTRIES.toLong())
        } else {
            require(wireCount <= MAX_COMPACT_BATCH_ENTRIES && CompactResultRules.compactCount(wireCount.toInt()))
        }
        return wireCount.toInt()
    }

    private fun requireAnchor(
        anchor: FundsOrderDispatch,
        firstSequence: Long,
        format: CompactResultFormat,
        independentSequences: Boolean,
    ) {
        require(format.policy == (anchor.context.stamp != null)) { "compact result policy differs from its frame" }
        val market = format == CompactResultFormat.MARKET
        val allowLimitIoc = format.hasImmediateLimitOrders
        val allowLimitFok = format == CompactResultFormat.LIMIT_WITH_FOK
        val firstDispatch = anchor.dispatchSequence
        require(if (independentSequences) firstDispatch < firstSequence else firstDispatch == firstSequence) {
            "compact dispatch and result frontiers differ from the frame format"
        }
        val takerType = if (market) OrderType.MARKET else OrderType.LIMIT
        require(
            firstDispatch in 1..firstSequence && anchor.order.orderType == takerType &&
                SparseOrderOrigin.canRepresent(
                    anchor,
                    anchor,
                    allowMarket = market,
                    allowLimitIoc = allowLimitIoc,
                    allowLimitFok = allowLimitFok,
                ),
        )
    }
}
