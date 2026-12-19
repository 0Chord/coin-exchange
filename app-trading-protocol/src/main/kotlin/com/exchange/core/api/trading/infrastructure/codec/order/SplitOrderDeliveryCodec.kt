package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.dispatch.PolicyDispatchSizing
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderInput
import com.exchange.core.order.OrderType
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message

/** 고정한 입력 계약에 맞는 schema88 프레임만 읽고 쓴다. 기존 통합 v2/v3 계약은 유지한다. */
class SplitOrderDeliveryCodec
    @JvmOverloads
    constructor(
        private val inputContractVersion: Int = 1,
        sharedAdmissionRequests: Boolean = false,
    ) {
        init {
            require(inputContractVersion in 1..2) { "unsupported split input contract" }
            require(!sharedAdmissionRequests || inputContractVersion == 2) { "common admission batches require contract 2" }
        }

        private val frame = OrderDeliveryFrame(inputContractVersion)
        private val fields = DispatchMapper(inputContractVersion)
        private val commands = OrderCommandCodec(inputContractVersion, frame, fields)
        private val admissions = SharedAdmissionCodec(inputContractVersion, sharedAdmissionRequests, frame, commands)
        private val compact = CompactDispatchCodec(frame, commands)
        private val replies = OrderReplyCodec(inputContractVersion, frame, fields)
        private val replyBatch = AdmissionReplyBatchCodec(inputContractVersion, frame, replies)

        fun encode(
            correlationId: Long,
            command: SplitOrderDeliveryCommand,
        ): ByteArray {
            if (command !is SplitOrderDeliveryCommand.ControlBatch) return commands.encode(correlationId, command)
            require(correlationId >= 0) { "negative split correlation" }
            return admissions.encodeSharedAdmissionCommands(
                correlationId,
                command.commands,
                MAX_SHARED_ADMISSION_BYTES,
                command.batchAcceptedReplies,
                command.includeSettlementProgress,
                compactGtc64 = command.commands.size == COMPACT_GTC_ADMISSION_ENTRIES,
                acceptsPolicyReplies = command.acceptsPolicyReplies,
            ) ?: throw IllegalArgumentException("admission batch cannot use the common input format")
        }

        fun encodeSharedAdmissionBatch(
            firstCorrelation: Long,
            commands: List<SplitOrderDeliveryCommand>,
            maximumPayload: Int,
            batchAcceptedReplies: Boolean = false,
            includeSettlementProgress: Boolean = false,
            allowCompactGtc64: Boolean = false,
        ): ByteArray? =
            admissions.encodeSharedAdmissionBatch(
                firstCorrelation,
                commands,
                maximumPayload,
                batchAcceptedReplies,
                includeSettlementProgress,
                allowCompactGtc64,
            )

        /** 입력 버전 2에서는 단일 프레임과 지정가 묶음을 모두 읽는다. */
        fun decode(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): SplitOrderDeliveryEnvelope =
            AdmissionMessageFormat.readValues {
                val sharedVersion = admissions.sharedAdmissionVersion(bytes, offset, length)
                if (sharedVersion != 0) {
                    return@readValues admissions.decodeSharedAdmissionBatch(bytes, offset, length, sharedVersion)
                }
                val encodedBatchKind =
                    if (inputContractVersion == 2 && offset >= 0 && length in HEADER_BYTES + 1..MAX_MESSAGE_BYTES &&
                        offset <= bytes.size - length
                    ) {
                        bytes[offset + VERSION_OFFSET + 1].toInt() and 255
                    } else {
                        0
                    }
                if (encodedBatchKind == (COMPACT_MARKET_DISPATCH_VERSION ushr Byte.SIZE_BITS)) {
                    return@readValues compact.decodeCompactDispatch(bytes, offset, length, COMPACT_MARKET_DISPATCH_VERSION)
                }
                if (encodedBatchKind == (COMPACT_LIMIT_DISPATCH_VERSION ushr Byte.SIZE_BITS)) {
                    return@readValues compact.decodeCompactDispatch(bytes, offset, length, COMPACT_LIMIT_DISPATCH_VERSION)
                }
                if (encodedBatchKind == (POLICY_LIMIT_DISPATCH_VERSION ushr Byte.SIZE_BITS)) {
                    return@readValues compact.decodeCompactDispatch(bytes, offset, length, POLICY_LIMIT_DISPATCH_VERSION)
                }
                val compressed = encodedBatchKind == (COMPRESSED_BATCH_VERSION ushr Byte.SIZE_BITS)
                commands.decode(bytes, offset, length, compressed)
            }

        fun encodeReply(reply: SplitOrderDeliveryReply): ByteArray = replies.encodeReply(reply)

        fun decodeReply(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): SplitOrderDeliveryReply = replies.decodeReply(bytes, offset, length)

        fun encodeAcceptedReplies(
            replies: List<SplitOrderDeliveryReply>,
            settlementProgress: AdmissionSettlementProgress? = null,
            acceptsPolicyReplies: Boolean = true,
        ): ByteArray? = replyBatch.encodeAcceptedReplies(replies, settlementProgress, acceptsPolicyReplies)

        fun decodeReplies(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
        ): List<SplitOrderDeliveryReply> = replyBatch.decodeReplies(bytes, offset, length)

        /** 조회한 연속 주문 중 실제 프레임 예산에 들어가는 앞부분을 고른다. */
        fun encodeApplyPrefix(
            correlationId: Long,
            inputs: List<FundsOrderDispatch>,
            fromIndex: Int,
            maxEntries: Int,
            maxFrameBytes: Int,
            compressBatch: Boolean = false,
            compactMarketBatch: Boolean = false,
            compactLimitBatch: Boolean = false,
        ): Pair<ByteArray, Int>? {
            require(correlationId >= 0 && fromIndex in inputs.indices && maxEntries in 1..MAX_BATCH_ENTRIES)
            val frameLimit = minOf(maxFrameBytes, MAX_MESSAGE_BYTES)
            val end = fromIndex + minOf(inputs.size - fromIndex, maxEntries)
            if (inputContractVersion == 2 && end - fromIndex >= MIN_COMPACT_DISPATCH_ENTRIES) {
                val enabled = if (inputs[fromIndex].order.orderType == OrderType.MARKET) compactMarketBatch else compactLimitBatch
                if (enabled) compact.encodeCompactDispatch(correlationId, inputs, fromIndex, end, frameLimit)?.let { return it }
            }
            val commonBytes =
                HEADER_BYTES + CodedOutputStream.computeInt64Size(SplitDeliveryCommand.CORRELATION_ID_FIELD_NUMBER, correlationId)
            val first = fields.dispatch(inputs[fromIndex])
            val singleSize = commonBytes + CodedOutputStream.computeMessageSize(SplitDeliveryCommand.APPLY_FIELD_NUMBER, first)
            if (singleSize > frameLimit) return null

            val builder = SplitDeliveryCommand.newBuilder().setCorrelationId(correlationId)
            if (inputContractVersion == 2 && end > fromIndex + 1) {
                val batch = SplitDispatchBatch.newBuilder().addEntries(first)
                val entriesField = SplitDispatchBatch.ENTRIES_FIELD_NUMBER
                val batchTagBytes = CodedOutputStream.computeTagSize(SplitDeliveryCommand.APPLY_BATCH_FIELD_NUMBER)
                var bodySize = CodedOutputStream.computeMessageSize(entriesField, first)
                for (index in fromIndex + 1 until end) {
                    val next = inputs[index]
                    commands.requireNextDispatch(inputs[fromIndex], inputs[index - 1], next)
                    val wire = fields.dispatch(next)
                    val nextSize = bodySize + CodedOutputStream.computeMessageSize(entriesField, wire)
                    val frameSize = commonBytes + batchTagBytes + CodedOutputStream.computeUInt32SizeNoTag(nextSize) + nextSize
                    if (frameSize > frameLimit) break
                    batch.addEntries(wire)
                    bodySize = nextSize
                }
                if (batch.entriesCount > 1) {
                    builder.applyBatch = batch.build()
                    val compress = compressBatch && batch.entriesCount >= SplitBatchCompression.MIN_ENTRIES
                    return frame.frame(COMMAND_KIND, builder.build(), compress = compress) to batch.entriesCount
                }
            }
            builder.apply = first
            return frame.frame(COMMAND_KIND, builder.build()) to 1
        }

        companion object {
            const val HEADER_BYTES = 8
            const val MAX_MESSAGE_BYTES = 32_768
            const val MAX_BODY_BYTES = MAX_MESSAGE_BYTES - HEADER_BYTES
            const val MAX_BATCH_ENTRIES = 64
            const val MAX_SHARED_ADMISSION_ENTRIES = 32
            const val COMPACT_GTC_ADMISSION_ENTRIES = 64
            const val MAX_SHARED_ADMISSION_BYTES = 1_344
            internal const val SHARED_BATCH_PREFIX_BYTES = Byte.SIZE_BYTES + Short.SIZE_BYTES
            internal const val SHARED_ROW_FIXED_BYTES = 3 * Long.SIZE_BYTES + Int.SIZE_BYTES
            internal const val COMPRESSED_BATCH_VERSION = 0x4002
            internal const val COMPACT_MARKET_DISPATCH_VERSION = 0x4102
            internal const val COMPACT_LIMIT_DISPATCH_VERSION = 0x4202
            internal const val POLICY_LIMIT_DISPATCH_VERSION = 0x4302
            internal const val MIN_COMPACT_DISPATCH_ENTRIES = 8

            // 시장가 묶음을 이전 지정가 전용 헤더에서 해석하지 않는다.
            internal const val MARKET_ADMISSION_VERSION_FLAG = 0x0800
            internal const val ADMISSION_BATCH_CODE = "ADMISSION_BATCH"
            internal const val CAPACITY_RETRY_CODE = "RETRYABLE_CAPACITY"
            internal const val VERSION_OFFSET = 6
            internal const val COMMAND_KIND = 1
            internal const val REPLY_KIND = 2
            internal const val SCHEMA = 88
            internal const val MAX_MARKETS = 128

            /**
             * 크기 계산용 상위 경계다. 문자열은 각각 UTF-8 256바이트로 둔다.
             * 정수는 가장 긴 인코딩으로 두고 선택적인 예약 반환 필드도 포함한다.
             * 이 합성 값은 디코딩이나 업무 상태에 넣지 않는다.
             */
            fun maximumDispatchFrameBytes(inputContractVersion: Int = 1): Int {
                require(inputContractVersion in 1..2)

                fun maximum(message: Message): Message {
                    val builder = message.toBuilder()
                    for (field in message.descriptorForType.fields) {
                        if (PolicyDispatchSizing.isDynamic(field)) continue
                        if (inputContractVersion == 1 && message is SplitDispatch && field.number >= 9) continue
                        if (inputContractVersion == 1 && message is SplitOrderInput && field.number == 10) continue
                        check(!field.isRepeated)
                        val value: Any =
                            when (field.javaType) {
                                JavaType.INT -> -1
                                JavaType.LONG -> -1L
                                JavaType.STRING -> "x".repeat(AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
                                JavaType.ENUM -> field.enumType.values.maxBy { it.number }
                                JavaType.MESSAGE -> maximum(builder.newBuilderForField(field).build())
                                else -> error("unsupported dispatch sizing field ${field.name}")
                            }
                        builder.setField(field, value)
                    }
                    return builder.build()
                }
                val fixed = maximum(SplitDispatch.getDefaultInstance()) as SplitDispatch
                val initial = PolicyDispatchSizing.maximumInitial(fixed)
                val dispatch =
                    if (inputContractVersion == 1) {
                        initial
                    } else {
                        maxOf(initial, PolicyDispatchSizing.maximum(fixed), compareBy { it.serializedSize })
                    }
                return HEADER_BYTES +
                    SplitDeliveryCommand
                        .newBuilder()
                        .setCorrelationId(-1L)
                        .setApply(dispatch)
                        .build()
                        .serializedSize
            }
        }
    }
