package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.BatchPolicyStamp
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.LIMIT_FOK_ORIGIN_OFFSET
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.LIMIT_IOC_ORIGIN_OFFSET
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MARKET_ORIGIN_OFFSET
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.google.protobuf.CodedOutputStream
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide

/** 한 묶음에서 같은 주문은 한 번만 쓰고, 체결 행에는 주문 번호와 maker 수량의 변화만 저장한다. */
internal class CompactResultTable(
    private val results: List<MatchingResultEnvelope>,
    private val market: Boolean,
    private val compactGtc32: Boolean,
) {
    private val anchor = results.first().input
    private val firstDispatch = anchor.dispatchSequence
    private val origins = ArrayList<FundsOrderDispatch>(results.size + 1)
    private val originIndices = HashMap<Long, Int>(results.size * 2)
    private val allowImmediateLimitOrders = !market && !compactGtc32
    private val takerRefs = IntArray(results.size)
    private val makerRefs = IntArray(results.size)
    private val makerQuantities = LongArray(results.size)
    private val previousMakerQuantity = LongArray(2 * results.size + 1)
    private var rowBytes = 0
    private var containsLimitIoc = false
    private var containsLimitFok = false
    val originCount: Int get() = origins.size

    fun reference(origin: FundsOrderDispatch): Int {
        val known = originIndices[origin.dispatchSequence]
        if (known != null) return if (origins[known - 1] == origin) known else 0
        val sparse =
            SparseOrderOrigin.canRepresent(
                anchor,
                origin,
                allowMarket = market,
                allowLimitIoc = allowImmediateLimitOrders,
                allowLimitFok = allowImmediateLimitOrders,
            )
        if (!sparse) return 0
        origins.add(origin)
        originIndices[origin.dispatchSequence] = origins.size
        return origins.size
    }

    fun append(
        index: Int,
        takerRef: Int,
        makerRef: Int,
        makerBefore: Long,
    ) {
        val result = results[index]
        val timeInForce = result.input.order.timeInForce
        containsLimitIoc = containsLimitIoc || (!market && timeInForce == TimeInForce.IOC)
        containsLimitFok = containsLimitFok || (!market && timeInForce == TimeInForce.FOK)
        val previous = previousMakerQuantity[makerRef]
        takerRefs[index] = takerRef
        makerRefs[index] = makerRef
        makerQuantities[index] = makerBefore - previous
        previousMakerQuantity[makerRef] = makerBefore
        rowBytes += CodedOutputStream.computeUInt32SizeNoTag(takerRef) + CodedOutputStream.computeUInt32SizeNoTag(makerRef)
        rowBytes +=
            if (previous == 0L) {
                CodedOutputStream.computeUInt64SizeNoTag(makerBefore)
            } else {
                CodedOutputStream.computeSInt64SizeNoTag(makerBefore - previous)
            }
        if (market) {
            val termination = result.events[1] as MarketOrderTerminated
            rowBytes +=
                1 + CodedOutputStream.computeUInt64SizeNoTag(termination.executedQuantity.value) +
                CodedOutputStream.computeUInt64SizeNoTag(termination.executedQuoteAmount.value) +
                CodedOutputStream.computeUInt64SizeNoTag(termination.actualFee.value)
        }
    }

    fun bodySize(): Int {
        var bodySize = rowBytes
        if (anchor.context.stamp != null) bodySize += BatchPolicyStamp.HASH_BYTES * (originCount - 1)
        for (index in 1 until origins.size) {
            val origin = origins[index]
            bodySize += CodedOutputStream.computeSInt64SizeNoTag(origin.dispatchSequence - firstDispatch) +
                CodedOutputStream.computeStringSizeNoTag(ResultWireChecks.text(origin.order.userId.value)) + 1
            bodySize +=
                if (origin.order.orderType == OrderType.MARKET) {
                    CodedOutputStream.computeUInt64SizeNoTag(origin.reservation.reservedAmount.value)
                } else {
                    CodedOutputStream.computeUInt64SizeNoTag(checkNotNull(origin.order.price).value) +
                        CodedOutputStream.computeUInt64SizeNoTag(checkNotNull(origin.order.quantity).value) +
                        CodedOutputStream.computeUInt64SizeNoTag(origin.reservation.reservedAmount.value) +
                        CodedOutputStream.computeUInt64SizeNoTag(origin.reservation.initialFeeReserveAmount.value)
                }
        }
        return bodySize
    }

    fun format(): CompactResultFormat =
        when {
            anchor.context.stamp != null -> if (compactGtc32) CompactResultFormat.POLICY_GTC_32 else CompactResultFormat.POLICY_GTC
            compactGtc32 -> CompactResultFormat.LIMIT_GTC_32
            market -> CompactResultFormat.MARKET
            containsLimitFok -> CompactResultFormat.LIMIT_WITH_FOK
            containsLimitIoc -> CompactResultFormat.LIMIT_WITH_IOC
            else -> CompactResultFormat.LIMIT_GTC
        }

    fun writeTo(output: CodedOutputStream) {
        writeOrders(output)
        writeRows(output)
    }

    private fun writeOrders(output: CodedOutputStream) {
        for (index in 1 until origins.size) {
            val origin = origins[index]
            output.writeSInt64NoTag(origin.dispatchSequence - firstDispatch)
            output.writeStringNoTag(origin.order.userId.value)
            val side = if (origin.order.side == Side.BUY) WireSide.BUY_VALUE else WireSide.SELL_VALUE
            if (origin.order.orderType == OrderType.MARKET) {
                output.writeEnumNoTag(side + MARKET_ORIGIN_OFFSET)
                output.writeUInt64NoTag(origin.reservation.reservedAmount.value)
            } else {
                val orderKind =
                    when (origin.order.timeInForce) {
                        TimeInForce.GTC -> side
                        TimeInForce.IOC -> side + LIMIT_IOC_ORIGIN_OFFSET
                        TimeInForce.FOK -> side + LIMIT_FOK_ORIGIN_OFFSET
                        TimeInForce.GTD -> error("compact origin cannot contain a GTD deadline")
                    }
                output.writeEnumNoTag(orderKind)
                output.writeUInt64NoTag(checkNotNull(origin.order.price).value)
                output.writeUInt64NoTag(checkNotNull(origin.order.quantity).value)
                output.writeUInt64NoTag(origin.reservation.reservedAmount.value)
                output.writeUInt64NoTag(origin.reservation.initialFeeReserveAmount.value)
                origin.context.stamp?.let { BatchPolicyStamp.writeHash(output, it) }
            }
        }
    }

    private fun writeRows(output: CodedOutputStream) {
        previousMakerQuantity.fill(0)
        for (index in results.indices) {
            val makerRef = makerRefs[index]
            output.writeUInt32NoTag(takerRefs[index])
            output.writeUInt32NoTag(makerRef)
            val previous = previousMakerQuantity[makerRef]
            val delta = makerQuantities[index]
            if (previous == 0L) output.writeUInt64NoTag(delta) else output.writeSInt64NoTag(delta)
            previousMakerQuantity[makerRef] = previous + delta
            if (market) {
                val termination = results[index].events[1] as MarketOrderTerminated
                output.writeUInt32NoTag(CompactResultRules.compactTerminationReason(termination.reason))
                output.writeUInt64NoTag(termination.executedQuantity.value)
                output.writeUInt64NoTag(termination.executedQuoteAmount.value)
                output.writeUInt64NoTag(termination.actualFee.value)
            }
        }
    }
}
