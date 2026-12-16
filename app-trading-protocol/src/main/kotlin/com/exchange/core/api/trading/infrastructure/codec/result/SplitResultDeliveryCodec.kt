package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderReservationMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResultBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitSettlementProgress
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.execution.TradingLifecycle

/** 결과는 schema89의 독립 프레임 하나로 보내며 ID·원본·정책을 외부 설정에서 보충하지 않는다. */
class SplitResultDeliveryCodec internal constructor(
    val inputContractVersion: Int,
    private val batchCompressionEnabled: Boolean,
    compactValidation: CompactResultValidation?,
) {
    constructor(
        inputContractVersion: Int = 1,
        batchCompressionEnabled: Boolean = false,
    ) : this(inputContractVersion, batchCompressionEnabled, null)

    init {
        require(inputContractVersion in 1..2) { "unsupported result input contract" }
        require(!batchCompressionEnabled || inputContractVersion == 2) { "result batch compression requires input contract 2" }
    }

    private val fields = DispatchMapper(inputContractVersion)
    private val reservations = OrderReservationMapper(inputContractVersion)
    private val frames = ResultDeliveryFrame(inputContractVersion)
    private val contract = ResultContract(inputContractVersion)
    private val mapper = ResultMapper(inputContractVersion, fields, reservations, contract)
    private val encoder = CompactResultEncoder(inputContractVersion, fields, frames, mapper, contract)
    private val decoder = CompactResultDecoder(inputContractVersion, fields, frames, mapper, compactValidation ?: contract)

    fun encode(
        correlationId: Long,
        command: SplitResultDeliveryCommand,
    ): ByteArray {
        require(correlationId >= 0)
        val builder = SplitResultCommand.newBuilder().setCorrelationId(correlationId)
        when (command) {
            SplitResultDeliveryCommand.DescribePeer -> {
                builder.describePeer = true
            }

            SplitResultDeliveryCommand.ExpireDue -> {
                require(inputContractVersion == 2)
                builder.expireDue = true
            }

            is SplitResultDeliveryCommand.Apply -> {
                builder.apply = mapper.result(command.result)
            }

            is SplitResultDeliveryCommand.ApplyBatch -> {
                contract.requireConsecutiveResults(command.results)
                builder.applyBatch = SplitMatchingResultBatch.newBuilder().addAllResults(command.results.map(mapper::result)).build()
            }

            is SplitResultDeliveryCommand.Progress -> {
                contract.requireContext(command.stream, command.context)
                builder.progress =
                    SplitSettlementProgress
                        .newBuilder()
                        .setStream(
                            mapper.stream(command.stream),
                        ).setContext(reservations.context(command.context))
                        .build()
            }

            is SplitResultDeliveryCommand.RecordAck -> {
                builder.recordAck = mapper.ack(command.ack)
            }
        }
        val compress =
            batchCompressionEnabled && command is SplitResultDeliveryCommand.ApplyBatch &&
                command.results.size >= SplitBatchCompression.MIN_ENTRIES
        return frames.frame(COMMAND_KIND, builder.build(), compress)
    }

    fun decode(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        allowImmediateLimitCompact: Boolean = true,
        allowCompactGtc32: Boolean = true,
    ): SplitResultDeliveryEnvelope =
        AdmissionMessageFormat.readValues {
            val flags = frames.frameFlags(bytes, offset, length, COMMAND_KIND)
            val bodyOffset = offset + HEADER_BYTES
            val bodyLength = length - HEADER_BYTES
            val compactFlags = flags and INDEPENDENT_SEQUENCES_FLAG.inv()
            val compactFormat = CompactResultFormat.fromFlags(compactFlags)
            if (compactFormat != null) {
                val independentSequences = compactFlags != flags
                require(
                    allowImmediateLimitCompact || !compactFormat.hasImmediateLimitOrders,
                ) { "immediate limit compact batch is disabled" }
                require(allowCompactGtc32 || compactFormat != CompactResultFormat.LIMIT_GTC_32) {
                    "32-entry GTC compact batch is disabled"
                }
                if (compactFlags == compactFormat.plainFlag) {
                    return@readValues decoder.readCompactBatch(bytes, bodyOffset, bodyLength, compactFormat, independentSequences)
                }
                val plainLength = frames.expandedLength(bytes, bodyOffset, bodyLength, MAX_COMPACT_BODY_BYTES)
                val plain = SplitBatchCompression.rawBuffer(plainLength)
                SplitBatchCompression.decompress(bytes, bodyOffset + Int.SIZE_BYTES, bodyLength - Int.SIZE_BYTES, plain, 0, plainLength)
                return@readValues decoder.readCompactBatch(plain, 0, plainLength, compactFormat, independentSequences)
            }
            val wire =
                when (flags) {
                    0 -> frames.readCommandBody(bytes, bodyOffset, bodyLength)
                    LZ4_FLAG -> frames.readCompressedBatch(bytes, bodyOffset, bodyLength)
                    else -> throw IllegalArgumentException("unsupported result flags")
                }
            require(wire.hasCorrelationId() && wire.correlationId >= 0)
            val command =
                when (wire.bodyCase) {
                    SplitResultCommand.BodyCase.DESCRIBE_PEER -> {
                        require(wire.describePeer)
                        SplitResultDeliveryCommand.DescribePeer
                    }

                    SplitResultCommand.BodyCase.EXPIRE_DUE -> {
                        require(inputContractVersion == 2 && wire.expireDue)
                        SplitResultDeliveryCommand.ExpireDue
                    }

                    SplitResultCommand.BodyCase.APPLY -> {
                        SplitResultDeliveryCommand.Apply(mapper.result(wire.apply))
                    }

                    SplitResultCommand.BodyCase.APPLY_BATCH -> {
                        val results = wire.applyBatch.resultsList.map(mapper::result)
                        contract.requireConsecutiveResults(results)
                        SplitResultDeliveryCommand.ApplyBatch(results)
                    }

                    SplitResultCommand.BodyCase.PROGRESS -> {
                        ResultWireChecks.complete(wire.progress)
                        val stream = mapper.stream(wire.progress.stream)
                        val context = reservations.context(wire.progress.context)
                        contract.requireContext(stream, context)
                        SplitResultDeliveryCommand.Progress(stream, context)
                    }

                    SplitResultCommand.BodyCase.RECORD_ACK -> {
                        SplitResultDeliveryCommand.RecordAck(mapper.ack(wire.recordAck))
                    }

                    else -> {
                        throw IllegalArgumentException("missing result command body")
                    }
                }
            SplitResultDeliveryEnvelope(wire.correlationId, command)
        }

    fun tryEncodeCompactBatch(
        correlationId: Long,
        results: List<MatchingResultEnvelope>,
        maxFrameBytes: Int,
        allowMarket: Boolean = false,
        allowCompactGtc32: Boolean = false,
    ): ByteArray? = encoder.tryEncodeCompactBatch(correlationId, results, maxFrameBytes, allowMarket, allowCompactGtc32)

    fun encodeReply(reply: SplitResultDeliveryReply): ByteArray {
        require(reply.correlationId >= 0 && reply.appliedLogPosition >= 0)
        val builder =
            SplitResultReply
                .newBuilder()
                .setCorrelationId(reply.correlationId)
                .setCode(ResultWireChecks.text(reply.code))
                .setRole(fields.role(reply.role))
                .setLineage(fields.lineage(reply.lineage))
                .setTopologySha256(ResultWireChecks.fingerprint(reply.topologySha256))
                .setAppliedLogPosition(reply.appliedLogPosition)
        reply.ack?.let { builder.ack = mapper.ack(it) }
        reply.expectedSequence?.let { builder.expectedSequence = it.also { require(it > 0) } }
        reply.resultIssued?.let { builder.resultIssued = it.also { require(it >= 0) } }
        reply.lifecycle?.let { builder.lifecycle = it.name }
        return frames.frame(REPLY_KIND, builder.build())
    }

    fun decodeReply(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): SplitResultDeliveryReply =
        AdmissionMessageFormat.readValues {
            frames.validate(bytes, offset, length, REPLY_KIND, SplitResultReply.getDescriptor())
            val wire = SplitResultReply.parser().parseFrom(bytes, offset + HEADER_BYTES, length - HEADER_BYTES)
            ResultWireChecks.complete(wire, setOf("ack", "expected_sequence", "result_issued", "lifecycle"))
            require(wire.correlationId >= 0 && wire.appliedLogPosition >= 0)
            SplitResultDeliveryReply(
                wire.correlationId,
                ResultWireChecks.text(wire.code),
                fields.role(wire.role),
                fields.lineage(wire.lineage),
                ResultWireChecks.fingerprint(wire.topologySha256),
                wire.appliedLogPosition,
                if (wire.hasAck()) mapper.ack(wire.ack) else null,
                if (wire.hasExpectedSequence()) wire.expectedSequence.also { require(it > 0) } else null,
                if (wire.hasResultIssued()) wire.resultIssued.also { require(it >= 0) } else null,
                if (wire.hasLifecycle()) TradingLifecycle.valueOf(wire.lifecycle) else null,
            )
        }

    companion object {
        const val HEADER_BYTES = 12
        const val MAX_MESSAGE_BYTES = 2 * 1_024 * 1_024 - 32
        const val MAX_BODY_BYTES = MAX_MESSAGE_BYTES - HEADER_BYTES
        const val MAX_BATCH_ENTRIES = 64
        const val MAX_COMPACT_BATCH_ENTRIES = 96
        const val COMPACT_GTC_32_ENTRIES = 32
        const val MAX_RESULT_EVENTS = 16_384
        internal const val SCHEMA = 89
        internal const val COMMAND_KIND = 1
        internal const val REPLY_KIND = 2
        internal const val LZ4_FLAG = 3
        internal const val INDEPENDENT_SEQUENCES_FLAG = 0x20
        internal const val MARKET_ORIGIN_OFFSET = 2
        internal const val LIMIT_IOC_ORIGIN_OFFSET = 4
        internal const val LIMIT_FOK_ORIGIN_OFFSET = 6
        internal const val MAX_COMPACT_BODY_BYTES = 72 * 1_024

        fun maximumResultFrameBytes(
            maxLogicalBytes: Long,
            maxEvents: Int,
            inputContractVersion: Int = 1,
        ): Long = ResultFrameSizing.maximumResultFrameBytes(maxLogicalBytes, maxEvents, inputContractVersion)

        fun upperBound(
            maxLogicalBytes: Long,
            maxEvents: Int,
            inputContractVersion: Int = 1,
        ): Long = maximumResultFrameBytes(maxLogicalBytes, maxEvents, inputContractVersion)

        fun verifySizingContract(inputContractVersion: Int = 1) = ResultFrameSizing.verifySizingContract(inputContractVersion)
    }
}
