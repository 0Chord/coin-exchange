package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.COMMAND_KIND
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.COMPACT_GTC_32_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_COMPACT_BODY_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_MESSAGE_BYTES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.maximumResultFrameBytes
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.google.protobuf.CodedOutputStream

internal class CompactResultEncoder(
    private val inputContractVersion: Int,
    private val fields: DispatchMapper,
    private val frames: ResultDeliveryFrame,
    private val mapper: ResultMapper,
    private val contract: ResultContract,
) {
    /** 최초 주문과 전체 사건을 그대로 복원할 수 있는 연속 단일 체결을 짧은 프레임으로 보낸다. */
    fun tryEncodeCompactBatch(
        correlationId: Long,
        results: List<MatchingResultEnvelope>,
        maxFrameBytes: Int,
        allowMarket: Boolean = false,
        allowCompactGtc32: Boolean = false,
    ): ByteArray? {
        require(correlationId >= 0 && maxFrameBytes in HEADER_BYTES + 1..MAX_MESSAGE_BYTES)
        val compactGtc32 = allowCompactGtc32 && results.size == COMPACT_GTC_32_ENTRIES
        if (inputContractVersion != 2 || !(compactGtc32 || CompactResultRules.compactCount(results.size))) return null
        val first = results.first()
        val market = first.input.order.orderType == OrderType.MARKET
        if (market && (!allowMarket || compactGtc32)) return null
        val firstSequence = first.resultSequence
        val firstDispatch = first.input.dispatchSequence
        val firstEngine = first.engineSequenceBefore
        val minimumEvents = if (market) 2 else 1
        if (firstSequence !in firstDispatch..Long.MAX_VALUE - results.lastIndex ||
            firstDispatch !in 1..Long.MAX_VALUE - results.lastIndex ||
            firstEngine !in 0..Long.MAX_VALUE - minimumEvents * results.size
        ) {
            return null
        }
        val table = CompactResultTable(results, market, compactGtc32)
        var expandedBytes = HEADER_BYTES.toLong()
        var expectedEngine = firstEngine
        for ((index, result) in results.withIndex()) {
            val timeInForce = result.input.order.timeInForce
            if (timeInForce == TimeInForce.GTD || (compactGtc32 && timeInForce != TimeInForce.GTC)) return null
            val eventCount = if (market || timeInForce != TimeInForce.GTC) 2 else 1
            if (result.stream != first.stream || result.resultSequence != firstSequence + index ||
                result.input.dispatchSequence != firstDispatch + index || result.engineSequenceBefore != expectedEngine ||
                expectedEngine > Long.MAX_VALUE - eventCount
            ) {
                return null
            }
            val makerBefore = CompactResultRules.compactMakerQuantity(result, market, eventCount) ?: return null
            expectedEngine += eventCount
            val takerRef = table.reference(result.input)
            val makerRef = table.reference(result.effects[1].origin)
            if (takerRef == 0 || makerRef == 0) return null
            contract.requireResult(result)
            expandedBytes += maximumResultFrameBytes(result.canonicalBytes, eventCount, inputContractVersion)
            if (expandedBytes > MAX_MESSAGE_BYTES) return null
            table.append(index, takerRef, makerRef, makerBefore)
        }

        val wireStream = mapper.stream(first.stream)
        val wireAnchor = fields.dispatch(first.input)
        val bodySize =
            CodedOutputStream.computeUInt64SizeNoTag(correlationId) + CodedOutputStream.computeUInt32SizeNoTag(results.size) +
                CodedOutputStream.computeUInt64SizeNoTag(firstSequence) + CodedOutputStream.computeUInt64SizeNoTag(firstEngine) +
                CodedOutputStream.computeMessageSizeNoTag(wireStream) + CodedOutputStream.computeUInt32SizeNoTag(table.originCount) +
                CodedOutputStream.computeMessageSizeNoTag(wireAnchor) + table.bodySize()
        if (bodySize > MAX_COMPACT_BODY_BYTES) return null
        val encoded =
            frames.frame(
                COMMAND_KIND,
                bodySize,
                compress = true,
                compactFormat = table.format(),
                independentSequences = firstDispatch != firstSequence,
            ) { output ->
                output.writeUInt64NoTag(correlationId)
                output.writeUInt32NoTag(results.size)
                output.writeUInt64NoTag(firstSequence)
                output.writeUInt64NoTag(firstEngine)
                output.writeMessageNoTag(wireStream)
                output.writeUInt32NoTag(table.originCount)
                output.writeMessageNoTag(wireAnchor)
                table.writeTo(output)
            }
        return encoded.takeIf { it.size <= maxFrameBytes }
    }
}
