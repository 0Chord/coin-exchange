package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.BatchPolicyStamp
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.ADMISSION_BATCH_CODE
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.CAPACITY_RETRY_CODE
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_SHARED_ADMISSION_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.REPLY_KIND
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SCHEMA
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.VERSION_OFFSET
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.topology.PolicyStamp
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
        settlementProgress: AdmissionSettlementProgress?,
        acceptsPolicyReplies: Boolean,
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
        val policy = replies.firstNotNullOfOrNull { it.control?.admission }?.stamp
        if (policy != null && !acceptsPolicyReplies) return null
        var previous = 0L
        var retryRows = 0
        for ((index, reply) in replies.withIndex()) {
            val control = reply.control ?: return null
            if (reply.correlationId <= previous || !sharesHeader(reply, common) || !matchesControl(control, reply)) return null
            val receipt = control.admission
            previous = reply.correlationId
            size += CodedOutputStream.computeUInt64SizeNoTag(reply.correlationId)
            if (reply.code == AdmissionCode.ACCEPTED.name && receipt?.code == AdmissionCode.ACCEPTED) {
                if (!BatchPolicyStamp.canShare(policy, receipt.stamp)) return null
                size += CodedOutputStream.computeStringSizeNoTag(checkNotNull(receipt.orderId).value)
                size += CodedOutputStream.computeUInt64SizeNoTag(checkNotNull(receipt.admissionSequence))
                size += CodedOutputStream.computeUInt64SizeNoTag(checkNotNull(receipt.marketAdmissionSequence))
            } else if (settlementProgress != null && reply.code == CAPACITY_RETRY_CODE && receipt == null) {
                retryRows = retryRows or (1 shl index)
            } else {
                return null
            }
        }
        val stamp = policy?.let(PolicyCodec::encodeStamp)
        if (stamp != null) {
            val accepted = replies.size - retryRows.countOneBits()
            size += CodedOutputStream.computeByteArraySizeNoTag(stamp) + (accepted - 1) * BatchPolicyStamp.HASH_BYTES
        }
        if (size > SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES) return null
        val bytes = ByteArray(size)
        writeReplies(bytes, header, replies, settlementProgress, market, retryRows, stamp)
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
        firstStamp: ByteArray?,
    ) {
        val prefix = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        prefix.putShort((bytes.size - HEADER_BYTES).toShort())
        prefix.putShort(REPLY_KIND.toShort())
        prefix.putShort(SCHEMA.toShort())
        val format = AdmissionBatchFormat.batch(settlementProgress != null, firstStamp != null)
        prefix.putShort(checkNotNull(format.replyVersion).toShort())
        prefix.putShort(header.size.toShort())
        prefix.put(header)
        val output = CodedOutputStream.newInstance(bytes, prefix.position(), prefix.remaining())
        if (settlementProgress != null) {
            output.writeStringNoTag(checkNotNull(market))
            output.writeFixed64NoTag(settlementProgress.settledThrough)
            output.writeFixed32NoTag(retryRows)
        }
        if (firstStamp != null) output.writeByteArrayNoTag(firstStamp)
        val firstAccepted = retryRows.inv().countTrailingZeroBits()
        for ((index, reply) in replies.withIndex()) {
            output.writeUInt64NoTag(reply.correlationId)
            val receipt = reply.control?.admission ?: continue
            output.writeStringNoTag(checkNotNull(receipt.orderId).value)
            output.writeUInt64NoTag(checkNotNull(receipt.admissionSequence))
            output.writeUInt64NoTag(checkNotNull(receipt.marketAdmissionSequence))
            if (firstStamp != null && index != firstAccepted) BatchPolicyStamp.writeHash(output, checkNotNull(receipt.stamp))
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
            val format = AdmissionBatchFormat.fromReply(version) ?: return@readValues listOf(single.decodeReply(bytes, offset, length))
            frame.validate(bytes, offset, length, REPLY_KIND, version)
            require(length > HEADER_BYTES + Short.SIZE_BYTES)
            val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val metadataLength = prefix.short.toInt() and 65_535
            require(metadataLength in HEADER_BYTES + 1..prefix.remaining())
            val common = single.decodeReply(bytes, prefix.position(), metadataLength)
            val expectedCode = if (format.progress) ADMISSION_BATCH_CODE else AdmissionCode.ACCEPTED.name
            require(common.correlationId == 0L && common.code == expectedCode && common.role == TradingServiceRole.FUNDS)
            require(common.ack == null && common.expectedSequence == null && common.control == null && common.lifecycle != null)
            require(common.cancellation == null)
            val rowsOffset = prefix.position() + metadataLength
            readRows(bytes, rowsOffset, offset + length, format, common)
        }

    private fun readRows(
        bytes: ByteArray,
        rowsOffset: Int,
        end: Int,
        format: AdmissionBatchFormat,
        common: SplitOrderDeliveryReply,
    ): List<SplitOrderDeliveryReply> {
        val input = CodedInputStream.newInstance(bytes, rowsOffset, end - rowsOffset)
        val progress =
            if (format.progress) {
                val market = MarketId(BatchRowReader.readRowText(input, bytes, rowsOffset, end))
                val settledThrough = input.readFixed64()
                require(settledThrough >= 0)
                AdmissionSettlementProgress(market, settledThrough)
            } else {
                null
            }
        val retryRows = if (progress != null) input.readFixed32() else 0
        val firstAccepted = retryRows.inv().countTrailingZeroBits()
        require(!format.policy || firstAccepted < MAX_SHARED_ADMISSION_ENTRIES)
        val firstStamp = if (format.policy) readFirstStamp(input) else null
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
                            stamp =
                                when {
                                    firstStamp == null || index == firstAccepted -> firstStamp
                                    else -> BatchPolicyStamp.readWithHash(input, firstStamp)
                                },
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

    private fun readFirstStamp(input: CodedInputStream): PolicyStamp {
        val size = BatchRowReader.readRowSequence(input)
        require(size <= PolicyCodec.MAX_STAMP_BYTES)
        return PolicyCodec.decodeStamp(input.readRawBytes(size.toInt()))
    }
}
