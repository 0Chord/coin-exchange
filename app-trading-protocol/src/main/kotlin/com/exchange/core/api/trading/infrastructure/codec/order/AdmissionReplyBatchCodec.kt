package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.ADMISSION_BATCH_CODE
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.BATCHED_ACK_REPLY_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.CAPACITY_RETRY_CODE
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_SHARED_ADMISSION_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.REPLY_KIND
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SCHEMA
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SETTLEMENT_PROGRESS_REPLY_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.VERSION_OFFSET
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class AdmissionReplyBatchCodec(
    private val inputContractVersion: Int,
    private val frame: OrderDeliveryFrame,
    private val single: OrderReplyCodec,
) {
    /** 요청한 세션에는 공통 메타데이터를 한 번 보내고 개별 접수 응답을 이어 쓴다. */
    fun encodeAcceptedReplies(
        replies: List<SplitOrderDeliveryReply>,
        settlementProgress: AdmissionSettlementProgress? = null,
    ): ByteArray? {
        if (inputContractVersion != 2 || replies.size != MAX_SHARED_ADMISSION_ENTRIES) return null
        val first = replies.first()
        if (!isAdmissionReply(first)) return null
        val commonCode = if (settlementProgress == null) AdmissionCode.ACCEPTED.name else ADMISSION_BATCH_CODE
        val common = first.copy(correlationId = 0, code = commonCode, control = null)
        val header = single.encodeReply(common)
        var size = HEADER_BYTES + Short.SIZE_BYTES + header.size
        val market = settlementProgress?.let { OrderWireChecks.text(it.marketId.value) }
        if (market != null) {
            require(checkNotNull(settlementProgress).settledThrough >= 0)
            size += CodedOutputStream.computeStringSizeNoTag(market) + Long.SIZE_BYTES + Int.SIZE_BYTES
        }
        var previous = 0L
        var retryRows = 0
        for ((index, reply) in replies.withIndex()) {
            val control = reply.control ?: return null
            if (reply.correlationId <= previous || !sharesHeader(reply, common) || !matchesControl(control, reply)) return null
            val receipt = control.admission
            // The legacy row has no space for terms. Use complete individual replies.
            if (receipt?.stamp != null) return null
            previous = reply.correlationId
            size += CodedOutputStream.computeUInt64SizeNoTag(reply.correlationId)
            if (reply.code == AdmissionCode.ACCEPTED.name && receipt?.code == AdmissionCode.ACCEPTED) {
                size += CodedOutputStream.computeStringSizeNoTag(checkNotNull(receipt.orderId).value)
                size += CodedOutputStream.computeUInt64SizeNoTag(checkNotNull(receipt.admissionSequence))
                size += CodedOutputStream.computeUInt64SizeNoTag(checkNotNull(receipt.marketAdmissionSequence))
            } else if (settlementProgress != null && reply.code == CAPACITY_RETRY_CODE && receipt == null) {
                retryRows = retryRows or (1 shl index)
            } else {
                return null
            }
        }
        val bytes = ByteArray(size)
        writeReplies(bytes, header, replies, settlementProgress, market, retryRows)
        return bytes
    }

    private fun isAdmissionReply(reply: SplitOrderDeliveryReply): Boolean =
        reply.role == TradingServiceRole.FUNDS && reply.lifecycle != null && reply.policy == null &&
            reply.ack == null && reply.expectedSequence == null && reply.cancellation == null && reply.settlementProgress == null

    private fun sharesHeader(
        reply: SplitOrderDeliveryReply,
        common: SplitOrderDeliveryReply,
    ): Boolean =
        isAdmissionReply(reply) && reply.preparedActivationSha256 == null && reply.lineage == common.lineage &&
            reply.appliedLogPosition == common.appliedLogPosition && reply.topologySha256 == common.topologySha256 &&
            reply.lifecycle == common.lifecycle

    private fun matchesControl(
        control: BoundedTradingReply,
        reply: SplitOrderDeliveryReply,
    ): Boolean =
        control.correlationId == reply.correlationId && control.code == reply.code &&
            control.appliedLogPosition == reply.appliedLogPosition && control.lineage == reply.lineage &&
            control.epoch == null && control.retiredThrough == null && control.markets.isEmpty() &&
            control.lifecycle == null && control.lastAdmissionSequence == null && control.funding == null

    private fun writeReplies(
        bytes: ByteArray,
        header: ByteArray,
        replies: List<SplitOrderDeliveryReply>,
        settlementProgress: AdmissionSettlementProgress?,
        market: String?,
        retryRows: Int,
    ) {
        val prefix = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        prefix.putShort((bytes.size - HEADER_BYTES).toShort())
        prefix.putShort(REPLY_KIND.toShort())
        prefix.putShort(SCHEMA.toShort())
        val version = if (settlementProgress == null) BATCHED_ACK_REPLY_VERSION else SETTLEMENT_PROGRESS_REPLY_VERSION
        prefix.putShort(version.toShort())
        prefix.putShort(header.size.toShort())
        prefix.put(header)
        val output = CodedOutputStream.newInstance(bytes, prefix.position(), prefix.remaining())
        if (settlementProgress != null) {
            output.writeStringNoTag(checkNotNull(market))
            output.writeFixed64NoTag(settlementProgress.settledThrough)
            output.writeFixed32NoTag(retryRows)
        }
        for (reply in replies) {
            output.writeUInt64NoTag(reply.correlationId)
            val receipt = reply.control?.admission ?: continue
            output.writeStringNoTag(checkNotNull(receipt.orderId).value)
            output.writeUInt64NoTag(checkNotNull(receipt.admissionSequence))
            output.writeUInt64NoTag(checkNotNull(receipt.marketAdmissionSequence))
        }
        output.checkNoSpaceLeft()
    }

    /** 고정된 32행 각각의 재시도 여부가 한 비트에 대응한다. */
    fun decodeReplies(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): List<SplitOrderDeliveryReply> =
        AdmissionMessageFormat.readValues {
            if (inputContractVersion != 2 || offset < 0 || length < HEADER_BYTES || offset > bytes.size - length) {
                return@readValues listOf(single.decodeReply(bytes, offset, length))
            }
            val version =
                ByteBuffer
                    .wrap(bytes, offset + VERSION_OFFSET, Short.SIZE_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .short
                    .toInt()
            if (version != BATCHED_ACK_REPLY_VERSION && version != SETTLEMENT_PROGRESS_REPLY_VERSION) {
                return@readValues listOf(single.decodeReply(bytes, offset, length))
            }
            frame.validate(bytes, offset, length, REPLY_KIND, version)
            require(length > HEADER_BYTES + Short.SIZE_BYTES)
            val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val metadataLength = prefix.short.toInt() and 65_535
            require(metadataLength in HEADER_BYTES + 1..prefix.remaining())
            val common = single.decodeReply(bytes, prefix.position(), metadataLength)
            val expectedCode = if (version == SETTLEMENT_PROGRESS_REPLY_VERSION) ADMISSION_BATCH_CODE else AdmissionCode.ACCEPTED.name
            require(common.correlationId == 0L && common.code == expectedCode && common.role == TradingServiceRole.FUNDS)
            require(common.ack == null && common.expectedSequence == null && common.control == null && common.lifecycle != null)
            require(common.cancellation == null)
            val rowsOffset = prefix.position() + metadataLength
            readRows(bytes, rowsOffset, offset + length, version, common)
        }

    private fun readRows(
        bytes: ByteArray,
        rowsOffset: Int,
        end: Int,
        version: Int,
        common: SplitOrderDeliveryReply,
    ): List<SplitOrderDeliveryReply> {
        val input = CodedInputStream.newInstance(bytes, rowsOffset, end - rowsOffset)
        val progress =
            if (version == SETTLEMENT_PROGRESS_REPLY_VERSION) {
                val market = MarketId(BatchRowReader.readRowText(input, bytes, rowsOffset, end))
                val settledThrough = input.readFixed64()
                require(settledThrough >= 0)
                AdmissionSettlementProgress(market, settledThrough)
            } else {
                null
            }
        val retryRows = if (progress != null) input.readFixed32() else 0
        var previous = 0L
        val replies =
            List(MAX_SHARED_ADMISSION_ENTRIES) { index ->
                val correlation = BatchRowReader.readRowSequence(input)
                require(correlation > previous)
                previous = correlation
                val retry = (retryRows and (1 shl index)) != 0
                val code = if (retry) CAPACITY_RETRY_CODE else AdmissionCode.ACCEPTED.name
                val receipt =
                    if (retry) {
                        null
                    } else {
                        AdmissionReceipt(
                            AdmissionCode.ACCEPTED,
                            OrderId(BatchRowReader.readRowText(input, bytes, rowsOffset, end)),
                            BatchRowReader.readRowSequence(input),
                            BatchRowReader.readRowSequence(input),
                        )
                    }
                common.copy(
                    correlationId = correlation,
                    code = code,
                    control =
                        BoundedTradingReply(
                            correlation,
                            code,
                            common.appliedLogPosition,
                            receipt,
                            lineage = common.lineage,
                        ),
                    settlementProgress = if (index == 0) progress else null,
                )
            }
        require(input.isAtEnd)
        return replies
    }
}
