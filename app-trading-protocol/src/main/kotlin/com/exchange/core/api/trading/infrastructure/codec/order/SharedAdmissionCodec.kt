package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandEnvelope
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.BATCHED_ACK_REQUEST_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMMAND_KIND
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMPACT_GTC_ADMISSION_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMPACT_GTC_ADMISSION_REQUEST_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MARKET_ADMISSION_VERSION_FLAG
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_SHARED_ADMISSION_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_SHARED_ADMISSION_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SCHEMA
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SETTLEMENT_PROGRESS_REQUEST_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SHARED_ADMISSION_BATCH_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SHARED_BATCH_PREFIX_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SHARED_ROW_FIXED_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.VERSION_OFFSET
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.RequestToken
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class SharedAdmissionCodec(
    private val inputContractVersion: Int,
    private val sharedAdmissionRequests: Boolean,
    private val frame: OrderDeliveryFrame,
    private val single: OrderCommandCodec,
) {
    /** 같은 주문 원본을 공유하는 32건을 한 단편에 넣되 개별 요청 토큰은 유지한다. */
    internal fun encodeSharedAdmissionBatch(
        firstCorrelation: Long,
        commands: List<SplitOrderDeliveryCommand>,
        maximumPayload: Int,
        batchAcceptedReplies: Boolean = false,
        includeSettlementProgress: Boolean = false,
        allowCompactGtc64: Boolean = false,
    ): ByteArray? {
        require(sharedAdmissionRequests && inputContractVersion == 2)
        require(maximumPayload > 0)
        val compactGtc64 = allowCompactGtc64 && commands.size == COMPACT_GTC_ADMISSION_ENTRIES
        if ((!compactGtc64 && commands.size != MAX_SHARED_ADMISSION_ENTRIES) || firstCorrelation <= 0 ||
            firstCorrelation > Long.MAX_VALUE - commands.lastIndex
        ) {
            return null
        }
        val envelopes =
            commands.mapIndexed { index, command ->
                val control = command as? SplitOrderDeliveryCommand.Control ?: return null
                BoundedCommandEnvelope(firstCorrelation + index, control.command)
            }
        return encodeSharedAdmissionCommands(
            firstCorrelation,
            envelopes,
            maximumPayload,
            batchAcceptedReplies,
            includeSettlementProgress,
            compactGtc64,
        )
    }

    fun encodeSharedAdmissionCommands(
        firstCorrelation: Long,
        commands: List<BoundedCommandEnvelope>,
        maximumPayload: Int,
        batchAcceptedReplies: Boolean,
        includeSettlementProgress: Boolean,
        compactGtc64: Boolean,
    ): ByteArray? {
        require(sharedAdmissionRequests && inputContractVersion == 2)
        require(!includeSettlementProgress || batchAcceptedReplies)
        val expectedCount = if (compactGtc64) COMPACT_GTC_ADMISSION_ENTRIES else MAX_SHARED_ADMISSION_ENTRIES
        if (commands.size != expectedCount || firstCorrelation <= 0 ||
            commands.first().correlationId != firstCorrelation
        ) {
            return null
        }
        val first = commands.first().command as? BoundedTradingCommand.Admit ?: return null
        val intent = first.intent
        if (!canShareAdmission(first)) return null
        if (compactGtc64 && (!includeSettlementProgress || !canShareCompactGtcAdmission(first))) return null
        val replyVersion =
            when {
                compactGtc64 -> COMPACT_GTC_ADMISSION_REQUEST_VERSION
                includeSettlementProgress -> SETTLEMENT_PROGRESS_REQUEST_VERSION
                batchAcceptedReplies -> BATCHED_ACK_REQUEST_VERSION
                else -> SHARED_ADMISSION_BATCH_VERSION
            }
        val version = if (intent.orderType == OrderType.MARKET) replyVersion or MARKET_ADMISSION_VERSION_FLAG else replyVersion
        val seed = single.encode(firstCorrelation, SplitOrderDeliveryCommand.Control(first))
        val limit = minOf(maximumPayload, MAX_SHARED_ADMISSION_BYTES)
        var length = HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES + seed.size
        var previousCorrelation = firstCorrelation
        for (index in 1..commands.lastIndex) {
            val envelope = commands[index]
            val admission = envelope.command as? BoundedTradingCommand.Admit ?: return null
            if (admission.intent != intent || admission.allowLimitIoc != first.allowLimitIoc ||
                admission.allowLimitFok != first.allowLimitFok ||
                envelope.correlationId <= previousCorrelation
            ) {
                return null
            }
            val token = admission.token
            val user = OrderWireChecks.text(token.userId.value)
            val rowBytes =
                if (compactGtc64) {
                    CodedOutputStream.computeUInt64SizeNoTag(envelope.correlationId - previousCorrelation) +
                        CodedOutputStream.computeUInt32SizeNoTag(token.channel) + CodedOutputStream.computeUInt64SizeNoTag(token.epoch) +
                        CodedOutputStream.computeUInt64SizeNoTag(token.sequence)
                } else {
                    SHARED_ROW_FIXED_BYTES
                }
            length += rowBytes + CodedOutputStream.computeStringSizeNoTag(user)
            previousCorrelation = envelope.correlationId
            if (length > limit) return null
        }
        if (length > limit) return null
        val bytes = ByteArray(length)
        val prefix = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        prefix
            .putShort((length - HEADER_BYTES).toShort())
            .putShort(COMMAND_KIND.toShort())
            .putShort(SCHEMA.toShort())
            .putShort(version.toShort())
            .put(commands.size.toByte())
            .putShort(seed.size.toShort())
            .put(seed)
        val output = CodedOutputStream.newInstance(bytes, prefix.position(), length - prefix.position())
        previousCorrelation = firstCorrelation
        for (index in 1..commands.lastIndex) {
            val envelope = commands[index]
            val token = (envelope.command as BoundedTradingCommand.Admit).token
            if (compactGtc64) {
                output.writeUInt64NoTag(envelope.correlationId - previousCorrelation)
                output.writeStringNoTag(token.userId.value)
                output.writeUInt32NoTag(token.channel)
                output.writeUInt64NoTag(token.epoch)
                output.writeUInt64NoTag(token.sequence)
                previousCorrelation = envelope.correlationId
            } else {
                output.writeFixed64NoTag(envelope.correlationId)
                output.writeStringNoTag(token.userId.value)
                output.writeFixed32NoTag(token.channel)
                output.writeFixed64NoTag(token.epoch)
                output.writeFixed64NoTag(token.sequence)
            }
        }
        output.checkNoSpaceLeft()
        return bytes
    }

    private fun canShareAdmission(admission: BoundedTradingCommand.Admit): Boolean {
        val intent = admission.intent
        return when (intent.orderType) {
            OrderType.LIMIT -> {
                intent.quoteBudget == null &&
                    when (intent.timeInForce) {
                        TimeInForce.GTC -> true
                        TimeInForce.IOC -> admission.allowLimitIoc
                        TimeInForce.FOK -> admission.allowLimitFok
                        TimeInForce.GTD -> false
                    }
            }

            OrderType.MARKET -> {
                intent.timeInForce == TimeInForce.IOC && intent.price == null &&
                    when (intent.side) {
                        Side.BUY -> intent.quantity == null && intent.quoteBudget != null
                        Side.SELL -> intent.quantity != null && intent.quoteBudget == null
                    }
            }
        }
    }

    private fun canShareCompactGtcAdmission(admission: BoundedTradingCommand.Admit): Boolean =
        admission.intent.orderType == OrderType.LIMIT && admission.intent.timeInForce == TimeInForce.GTC &&
            !admission.allowLimitIoc && !admission.allowLimitFok

    /** Archive에 저장된 입력은 현재 발행 옵션에 관계없이 같은 계약으로 해독한다. */
    fun sharedAdmissionVersion(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (inputContractVersion != 2 || offset < 0 || length < HEADER_BYTES || offset > bytes.size - length) return 0
        val version =
            ByteBuffer
                .wrap(bytes, offset + VERSION_OFFSET, Short.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .short
                .toInt()
        if (version == COMPACT_GTC_ADMISSION_REQUEST_VERSION) return version
        return when (version and MARKET_ADMISSION_VERSION_FLAG.inv()) {
            SHARED_ADMISSION_BATCH_VERSION, BATCHED_ACK_REQUEST_VERSION, SETTLEMENT_PROGRESS_REQUEST_VERSION -> version
            else -> 0
        }
    }

    /** 마지막 token까지 검사한 뒤에만 반환한다. 호출자는 이 목록을 순서대로 접수한다. */
    fun decodeSharedAdmissionBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        version: Int,
    ): SplitOrderDeliveryEnvelope {
        require(length in HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES..MAX_SHARED_ADMISSION_BYTES)
        frame.validate(bytes, offset, length, COMMAND_KIND, version)
        val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val compactGtc64 = version == COMPACT_GTC_ADMISSION_REQUEST_VERSION
        val count = prefix.get().toInt() and 255
        val expectedCount = if (compactGtc64) COMPACT_GTC_ADMISSION_ENTRIES else MAX_SHARED_ADMISSION_ENTRIES
        require(count == expectedCount)
        val seedLength = prefix.short.toInt() and 65_535
        require(seedLength in HEADER_BYTES + 1..prefix.remaining())
        frame.validate(bytes, prefix.position(), seedLength, COMMAND_KIND)
        val first = single.decode(bytes, prefix.position(), seedLength)
        val admission = (first.command as? SplitOrderDeliveryCommand.Control)?.command as? BoundedTradingCommand.Admit
        require(admission != null && first.correlationId > 0)
        val intent = admission.intent
        val marketBatch = version and MARKET_ADMISSION_VERSION_FLAG != 0
        require(canShareAdmission(admission) && marketBatch == (intent.orderType == OrderType.MARKET))
        require(!compactGtc64 || canShareCompactGtcAdmission(admission))
        val replyVersion = version and MARKET_ADMISSION_VERSION_FLAG.inv()
        val rowsOffset = prefix.position() + seedLength
        val input = CodedInputStream.newInstance(bytes, rowsOffset, offset + length - rowsOffset)
        val commands = ArrayList<BoundedCommandEnvelope>(count)
        commands.add(BoundedCommandEnvelope(first.correlationId, admission))
        var previousCorrelation = first.correlationId
        repeat(count - 1) {
            val correlation =
                if (compactGtc64) {
                    val delta = BatchRowReader.readRowSequence(input)
                    require(delta <= Long.MAX_VALUE - previousCorrelation) { "admission batch correlation overflows" }
                    previousCorrelation + delta
                } else {
                    input.readFixed64()
                }
            require(correlation > previousCorrelation) { "admission batch correlations must increase" }
            val user = UserId(BatchRowReader.readRowText(input, bytes, rowsOffset, offset + length))
            val token =
                if (compactGtc64) {
                    val channel = BatchRowReader.readRowUnsigned(input)
                    require(channel <= Int.MAX_VALUE)
                    RequestToken(user, channel.toInt(), BatchRowReader.readRowSequence(input), BatchRowReader.readRowSequence(input))
                } else {
                    RequestToken(user, input.readFixed32(), input.readFixed64(), input.readFixed64())
                }
            commands.add(BoundedCommandEnvelope(correlation, admission.copy(token = token)))
            previousCorrelation = correlation
        }
        require(input.isAtEnd) { "trailing common admission bytes" }
        return SplitOrderDeliveryEnvelope(
            first.correlationId,
            SplitOrderDeliveryCommand.ControlBatch(
                commands,
                batchAcceptedReplies = replyVersion != SHARED_ADMISSION_BATCH_VERSION,
                includeSettlementProgress = replyVersion == SETTLEMENT_PROGRESS_REQUEST_VERSION || compactGtc64,
            ),
        )
    }
}
