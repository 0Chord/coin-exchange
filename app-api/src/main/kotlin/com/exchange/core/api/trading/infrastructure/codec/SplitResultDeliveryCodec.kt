package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitFundsSettledAck
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitLimitOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketOrderTerminated
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketTerminationReason
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEffect
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEvent
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingOutcome
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResult
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResultBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitNotExecutedReason
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderCancelRejected
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderCancelled
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderDisposition
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderEnteredBook
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderInput
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultDirection
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultStream
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitSettlementProgress
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitTradeExecuted
import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import com.google.protobuf.Parser
import com.google.protobuf.WireFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide

internal sealed interface SplitResultDeliveryCommand {
    data object DescribePeer : SplitResultDeliveryCommand

    data object ExpireDue : SplitResultDeliveryCommand

    data class Apply(
        val result: MatchingResultEnvelope,
    ) : SplitResultDeliveryCommand

    data class ApplyBatch(
        val results: List<MatchingResultEnvelope>,
    ) : SplitResultDeliveryCommand

    data class Progress(
        val stream: MatchingResultStream,
        val context: TradingMarketContext,
    ) : SplitResultDeliveryCommand

    data class RecordAck(
        val ack: MatchingFundsSettledAck,
    ) : SplitResultDeliveryCommand
}

internal data class SplitResultDeliveryEnvelope(
    val correlationId: Long,
    val command: SplitResultDeliveryCommand,
)

internal data class SplitResultDeliveryReply(
    val correlationId: Long,
    val code: String,
    val role: TradingServiceRole,
    val lineage: ClusterLineage,
    val topologySha256: String,
    val appliedLogPosition: Long,
    val ack: MatchingFundsSettledAck? = null,
    val expectedSequence: Long? = null,
    val resultIssued: Long? = null,
    val lifecycle: TradingLifecycle? = null,
)

/** 결과는 schema89의 독립 프레임 하나로 보내며 ID·원본·정책을 외부 설정에서 보충하지 않는다. */
internal class SplitResultDeliveryCodec(
    private val inputContractVersion: Int = 1,
    private val batchCompressionEnabled: Boolean = false,
    val fixtureCompactGtcResultProof: Boolean = false,
) {
    private val fields = SplitOrderDeliveryCodec(inputContractVersion)

    var fixtureCompactGtcProofRows: Long = 0
        private set

    init {
        require(inputContractVersion in 1..2) { "unsupported result input contract" }
        require(!batchCompressionEnabled || inputContractVersion == 2) { "result batch compression requires input contract 2" }
        require(!fixtureCompactGtcResultProof || inputContractVersion == 2) { "compact GTC result proof requires input contract 2" }
    }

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
                builder.apply = result(command.result)
            }

            is SplitResultDeliveryCommand.ApplyBatch -> {
                requireConsecutiveResults(command.results)
                builder.applyBatch = SplitMatchingResultBatch.newBuilder().addAllResults(command.results.map(::result)).build()
            }

            is SplitResultDeliveryCommand.Progress -> {
                requireContext(command.stream, command.context)
                builder.progress =
                    SplitSettlementProgress
                        .newBuilder()
                        .setStream(
                            stream(command.stream),
                        ).setContext(fields.context(command.context))
                        .build()
            }

            is SplitResultDeliveryCommand.RecordAck -> {
                builder.recordAck = ack(command.ack)
            }
        }
        val compress =
            batchCompressionEnabled && command is SplitResultDeliveryCommand.ApplyBatch &&
                command.results.size >= SplitBatchCompression.MIN_ENTRIES
        return frame(COMMAND_KIND, builder.build(), compress)
    }

    fun decode(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        allowImmediateLimitCompact: Boolean = true,
        allowCompactGtc32: Boolean = true,
    ): SplitResultDeliveryEnvelope =
        AdmissionMessageFormat.readValues {
            val flags = frameFlags(bytes, offset, length, COMMAND_KIND)
            val bodyOffset = offset + HEADER_BYTES
            val bodyLength = length - HEADER_BYTES
            val compactFlags = flags and INDEPENDENT_SEQUENCES_FLAG.inv()
            val compactFormat = CompactFormat.fromFlags(compactFlags)
            if (compactFormat != null) {
                val independentSequences = compactFlags != flags
                require(
                    allowImmediateLimitCompact || !compactFormat.hasImmediateLimitOrders,
                ) { "immediate limit compact batch is disabled" }
                require(allowCompactGtc32 || compactFormat != CompactFormat.LIMIT_GTC_32) {
                    "32-entry GTC compact batch is disabled"
                }
                if (compactFlags == compactFormat.plainFlag) {
                    return@readValues readCompactBatch(bytes, bodyOffset, bodyLength, compactFormat, independentSequences)
                }
                val plainLength = expandedLength(bytes, bodyOffset, bodyLength, MAX_COMPACT_BODY_BYTES)
                val plain = SplitBatchCompression.rawBuffer(plainLength)
                SplitBatchCompression.decompress(bytes, bodyOffset + Int.SIZE_BYTES, bodyLength - Int.SIZE_BYTES, plain, 0, plainLength)
                return@readValues readCompactBatch(plain, 0, plainLength, compactFormat, independentSequences)
            }
            val wire =
                when (flags) {
                    0 -> readCommandBody(bytes, bodyOffset, bodyLength)
                    LZ4_FLAG -> readCompressedBatch(bytes, bodyOffset, bodyLength)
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
                        SplitResultDeliveryCommand.Apply(result(wire.apply))
                    }

                    SplitResultCommand.BodyCase.APPLY_BATCH -> {
                        val results = wire.applyBatch.resultsList.map(::result)
                        requireConsecutiveResults(results)
                        SplitResultDeliveryCommand.ApplyBatch(results)
                    }

                    SplitResultCommand.BodyCase.PROGRESS -> {
                        complete(wire.progress)
                        val stream = stream(wire.progress.stream)
                        val context = fields.context(wire.progress.context)
                        requireContext(stream, context)
                        SplitResultDeliveryCommand.Progress(stream, context)
                    }

                    SplitResultCommand.BodyCase.RECORD_ACK -> {
                        SplitResultDeliveryCommand.RecordAck(ack(wire.recordAck))
                    }

                    else -> {
                        throw IllegalArgumentException("missing result command body")
                    }
                }
            SplitResultDeliveryEnvelope(wire.correlationId, command)
        }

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
        if (inputContractVersion != 2 || !(compactGtc32 || compactCount(results.size))) return null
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

        val anchor = first.input
        val origins = ArrayList<FundsOrderDispatch>(results.size + 1)
        val originIndices = HashMap<Long, Int>(results.size * 2)
        val allowImmediateLimitOrders = !market && !compactGtc32

        fun reference(origin: FundsOrderDispatch): Int {
            val known = originIndices[origin.dispatchSequence]
            if (known != null) return if (origins[known - 1] == origin) known else 0
            val sparse =
                isSparseOrigin(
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

        val takerRefs = IntArray(results.size)
        val makerRefs = IntArray(results.size)
        val makerQuantities = LongArray(results.size)
        val previousMakerQuantity = LongArray(2 * results.size + 1)
        var expandedBytes = HEADER_BYTES.toLong()
        var rowBytes = 0
        var expectedEngine = firstEngine
        var containsLimitIoc = false
        var containsLimitFok = false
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
            val makerBefore = compactMakerQuantity(result, market, eventCount) ?: return null
            expectedEngine += eventCount
            containsLimitIoc = containsLimitIoc || (!market && timeInForce == TimeInForce.IOC)
            containsLimitFok = containsLimitFok || (!market && timeInForce == TimeInForce.FOK)
            val takerRef = reference(result.input)
            val makerRef = reference(result.effects[1].origin)
            if (takerRef == 0 || makerRef == 0) return null
            requireResult(result)
            expandedBytes += maximumResultFrameBytes(result.canonicalBytes, eventCount, inputContractVersion)
            if (expandedBytes > MAX_MESSAGE_BYTES) return null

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

        val wireStream = stream(first.stream)
        val wireAnchor = fields.dispatch(anchor)
        var bodySize =
            CodedOutputStream.computeUInt64SizeNoTag(correlationId) + CodedOutputStream.computeUInt32SizeNoTag(results.size) +
                CodedOutputStream.computeUInt64SizeNoTag(firstSequence) + CodedOutputStream.computeUInt64SizeNoTag(firstEngine) +
                CodedOutputStream.computeMessageSizeNoTag(wireStream) + CodedOutputStream.computeUInt32SizeNoTag(origins.size) +
                CodedOutputStream.computeMessageSizeNoTag(wireAnchor) + rowBytes
        for (index in 1 until origins.size) {
            val origin = origins[index]
            bodySize += CodedOutputStream.computeSInt64SizeNoTag(origin.dispatchSequence - firstDispatch) +
                CodedOutputStream.computeStringSizeNoTag(text(origin.order.userId.value)) + 1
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
        if (bodySize > MAX_COMPACT_BODY_BYTES) return null

        previousMakerQuantity.fill(0)
        val compactFormat =
            when {
                compactGtc32 -> CompactFormat.LIMIT_GTC_32
                market -> CompactFormat.MARKET
                containsLimitFok -> CompactFormat.LIMIT_WITH_FOK
                containsLimitIoc -> CompactFormat.LIMIT_WITH_IOC
                else -> CompactFormat.LIMIT_GTC
            }
        val encoded =
            frame(
                COMMAND_KIND,
                bodySize,
                compress = true,
                compactFormat = compactFormat,
                independentSequences = firstDispatch != firstSequence,
            ) { output ->
                output.writeUInt64NoTag(correlationId)
                output.writeUInt32NoTag(results.size)
                output.writeUInt64NoTag(firstSequence)
                output.writeUInt64NoTag(firstEngine)
                output.writeMessageNoTag(wireStream)
                output.writeUInt32NoTag(origins.size)
                output.writeMessageNoTag(wireAnchor)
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
                    }
                }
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
                        output.writeUInt32NoTag(compactTerminationReason(termination.reason))
                        output.writeUInt64NoTag(termination.executedQuantity.value)
                        output.writeUInt64NoTag(termination.executedQuoteAmount.value)
                        output.writeUInt64NoTag(termination.actualFee.value)
                    }
                }
            }
        return encoded.takeIf { it.size <= maxFrameBytes }
    }

    private fun readCompactBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        format: CompactFormat,
        independentSequences: Boolean,
    ): SplitResultDeliveryEnvelope {
        require(inputContractVersion == 2 && length in 1..MAX_COMPACT_BODY_BYTES)
        val market = format == CompactFormat.MARKET
        val allowLimitIoc = format.hasImmediateLimitOrders
        val allowLimitFok = format == CompactFormat.LIMIT_WITH_FOK
        val minimumEvents = if (market) 2 else 1
        val input = CodedInputStream.newInstance(bytes, offset, length)

        fun <T : Message> message(
            parser: Parser<T>,
            descriptor: Descriptor,
        ): T {
            val size = readCompactUnsigned(input)
            require(size in 1..(length - input.totalBytesRead).toLong())
            val start = offset + input.totalBytesRead
            scan(bytes, start, size.toInt(), descriptor)
            val message = parser.parseFrom(bytes, start, size.toInt())
            input.skipRawBytes(size.toInt())
            return message
        }

        fun delta(): Long {
            val start = input.totalBytesRead
            val value = input.readSInt64()
            val consumed = input.totalBytesRead - start
            // Protobuf가 64비트 범위 밖의 종결 비트를 버리기 전에 확인한다.
            require(
                consumed == CodedOutputStream.computeSInt64SizeNoTag(value) &&
                    (consumed != 10 || bytes[offset + input.totalBytesRead - 1] == 1.toByte()),
            )
            return value
        }

        val correlationId = readCompactUnsigned(input)
        val wireCount = readCompactUnsigned(input)
        if (format == CompactFormat.LIMIT_GTC_32) {
            require(wireCount == COMPACT_GTC_32_ENTRIES.toLong())
        } else {
            require(wireCount <= MAX_COMPACT_BATCH_ENTRIES && compactCount(wireCount.toInt()))
        }
        val count = wireCount.toInt()
        val firstSequence = readCompactUnsigned(input)
        val firstEngine = readCompactUnsigned(input)
        require(firstSequence in 1..Long.MAX_VALUE - (count - 1) && firstEngine <= Long.MAX_VALUE - minimumEvents * count)
        val stream = stream(message(SplitResultStream.parser(), SplitResultStream.getDescriptor()))
        val wireOriginCount = readCompactUnsigned(input)
        require(wireOriginCount in (count + 1L)..(count * 2L))
        val originCount = wireOriginCount.toInt()
        val anchor = fields.dispatch(message(SplitDispatch.parser(), SplitDispatch.getDescriptor()))
        val firstDispatch = anchor.dispatchSequence
        require(if (independentSequences) firstDispatch < firstSequence else firstDispatch == firstSequence) {
            "compact dispatch and result frontiers differ from the frame format"
        }
        val takerType = if (market) OrderType.MARKET else OrderType.LIMIT
        require(
            firstDispatch in 1..firstSequence && anchor.order.orderType == takerType &&
                isSparseOrigin(anchor, anchor, allowMarket = market, allowLimitIoc = allowLimitIoc, allowLimitFok = allowLimitFok),
        )

        val proveGtcRows =
            fixtureCompactGtcResultProof && (format == CompactFormat.LIMIT_GTC || format == CompactFormat.LIMIT_GTC_32)
        if (proveGtcRows) {
            requireContext(stream, anchor.context)
            require(anchor.stream == dispatchStream(stream)) { "result original stream or context differs" }
        }

        val origins = ArrayList<FundsOrderDispatch>(originCount)
        val originSequences = HashSet<Long>(originCount)
        origins.add(anchor)
        originSequences.add(anchor.dispatchSequence)
        repeat(originCount - 1) {
            val sequence = addCompactDelta(firstDispatch, delta())
            val added = originSequences.add(sequence)
            require(sequence > 0 && added) { "duplicate or invalid compact result origin" }
            val stringStart = offset + input.totalBytesRead
            require(stringStart < offset + length)
            val firstByte = bytes[stringStart].toInt() and 0xFF
            val userLength =
                if (firstByte < 128) {
                    firstByte
                } else {
                    require(stringStart + 1 < offset + length)
                    val secondByte = bytes[stringStart + 1].toInt() and 0xFF
                    require(secondByte in 1..2)
                    (firstByte and 0x7F) + 128 * secondByte
                }
            require(userLength in 1..AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
            val userId = UserId(text(input.readStringRequireUtf8()))
            val originType = readCompactUnsigned(input)
            val marketOrigin = market && originType in 3L..4L
            val iocOrigin = allowLimitIoc && originType in 5L..6L
            val fokOrigin = allowLimitFok && originType in 7L..8L
            val sideCode =
                when {
                    marketOrigin -> originType - MARKET_ORIGIN_OFFSET
                    iocOrigin -> originType - LIMIT_IOC_ORIGIN_OFFSET
                    fokOrigin -> originType - LIMIT_FOK_ORIGIN_OFFSET
                    else -> originType
                }
            val side =
                when (sideCode) {
                    WireSide.BUY_VALUE.toLong() -> Side.BUY
                    WireSide.SELL_VALUE.toLong() -> Side.SELL
                    else -> throw IllegalArgumentException("invalid compact result side")
                }
            if (marketOrigin) {
                val reserve = Amount(readCompactUnsigned(input))
                val quantity = if (side == Side.SELL) Quantity(reserve.value) else null
                val budget = if (side == Side.BUY) reserve else null
                origins.add(sparseOrigin(anchor, sequence, userId, side, null, quantity, reserve, Amount.ZERO, budget))
            } else {
                val price = Price(readCompactUnsigned(input))
                val quantity = Quantity(readCompactUnsigned(input))
                val reservedAmount = Amount(readCompactUnsigned(input))
                val initialFee = Amount(readCompactUnsigned(input))
                origins.add(
                    sparseOrigin(
                        anchor,
                        sequence,
                        userId,
                        side,
                        price,
                        quantity,
                        reservedAmount,
                        initialFee,
                        timeInForce =
                            when {
                                fokOrigin -> TimeInForce.FOK
                                iocOrigin -> TimeInForce.IOC
                                else -> TimeInForce.GTC
                            },
                    ),
                )
            }
        }

        var nextOrigin = 1

        fun reference(): Int {
            val index = readCompactUnsigned(input)
            require(index in 1L..originCount.toLong() && index <= nextOrigin) { "invalid compact result origin reference" }
            if (index.toInt() == nextOrigin) nextOrigin++
            return index.toInt()
        }

        val previousMakerQuantity = LongArray(originCount + 1)
        val results = ArrayList<MatchingResultEnvelope>(count)
        var expandedBytes = HEADER_BYTES.toLong()
        var engineBefore = firstEngine
        var containsLimitIoc = false
        var containsLimitFok = false
        repeat(count) { index ->
            val taker = origins[reference() - 1]
            val makerRef = reference()
            val maker = origins[makerRef - 1]
            val previous = previousMakerQuantity[makerRef]
            val before = if (previous == 0L) readCompactUnsigned(input) else addCompactDelta(previous, delta())
            require(
                taker.dispatchSequence == firstDispatch + index && maker.dispatchSequence < taker.dispatchSequence &&
                    maker.order.side != taker.order.side && taker.order.orderType == takerType &&
                    maker.order.orderType == OrderType.LIMIT && maker.order.timeInForce == TimeInForce.GTC,
            ) { "invalid compact result order or quantity" }
            val makerPrice = checkNotNull(maker.order.price)
            val timeInForce = taker.order.timeInForce
            val eventCount = if (market || timeInForce != TimeInForce.GTC) 2 else 1
            require(engineBefore <= Long.MAX_VALUE - eventCount) { "compact engine frontier overflows" }
            val engineAfter = engineBefore + eventCount
            containsLimitIoc = containsLimitIoc || (!market && timeInForce == TimeInForce.IOC)
            containsLimitFok = containsLimitFok || (!market && timeInForce == TimeInForce.FOK)
            val termination = if (market) readCompactTermination(input, taker, makerPrice, engineAfter) else null
            val quantity = termination?.executedQuantity ?: checkNotNull(taker.order.quantity)
            require(quantity.value > 0 && before in quantity.value..checkNotNull(maker.order.quantity).value)
            if (!market) {
                val takerPrice = checkNotNull(taker.order.price)
                require(if (taker.order.side == Side.BUY) makerPrice <= takerPrice else makerPrice >= takerPrice)
            } else if (taker.order.side == Side.SELL) {
                require(quantity.value == minOf(checkNotNull(taker.order.quantity).value, before))
            } else if (before != quantity.value) {
                require(termination?.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED)
            }
            previousMakerQuantity[makerRef] = before
            val after = before - quantity.value
            val effects =
                listOf(
                    if (termination == null) {
                        MatchingOrderEffect(taker, quantity, Quantity.ZERO, limitTakerDisposition(timeInForce))
                    } else {
                        MatchingOrderEffect(
                            taker,
                            taker.order.quantity,
                            termination.remainingQuantity,
                            MatchingOrderDisposition.MARKET_TERMINATED,
                        )
                    },
                    MatchingOrderEffect(maker, Quantity(before), Quantity(after), makerDisposition(after)),
                )
            val trade =
                TradeExecuted(
                    stream.marketId,
                    engineBefore + 1,
                    maker.order.orderId,
                    taker.order.orderId,
                    maker.order.userId,
                    taker.order.userId,
                    taker.order.side,
                    makerPrice,
                    quantity,
                )
            val events =
                when {
                    termination != null -> {
                        listOf(trade, termination)
                    }

                    timeInForce == TimeInForce.IOC -> {
                        listOf(trade, LimitIocTerminated(stream.marketId, engineAfter, taker.order.orderId, quantity, Quantity.ZERO))
                    }

                    timeInForce == TimeInForce.FOK -> {
                        listOf(trade, LimitFokTerminated(stream.marketId, engineAfter, taker.order.orderId, quantity, Quantity.ZERO))
                    }

                    else -> {
                        listOf(trade)
                    }
                }
            val result =
                MatchingResultEnvelope(
                    stream = stream,
                    resultSequence = firstSequence + index,
                    input = taker,
                    outcome = MatchingOutcome.MATCHED,
                    reason = null,
                    engineSequenceBefore = engineBefore,
                    engineSequenceAfter = engineAfter,
                    events = events,
                    effects = effects,
                )
            // GTC rows share the checked anchor's stream and context. Sparse origins derive the
            // order and reservation identity from each distinct sequence. The row checks above fix
            // the two effects and the one trade, including their quantities and engine order.
            if (!proveGtcRows) requireResult(result)
            expandedBytes += maximumResultFrameBytes(result.canonicalBytes, eventCount, inputContractVersion)
            require(expandedBytes <= MAX_MESSAGE_BYTES) { "expanded settlement batch exceeds frame limit" }
            results.add(result)
            engineBefore = engineAfter
        }
        require(format != CompactFormat.LIMIT_WITH_IOC || containsLimitIoc) { "limit IOC result batch has no IOC" }
        require(!allowLimitFok || containsLimitFok) { "limit FOK result batch has no FOK" }
        require(nextOrigin == originCount + 1 && input.isAtEnd) { "unused compact result origin or trailing data" }
        if (proveGtcRows) fixtureCompactGtcProofRows += count
        return SplitResultDeliveryEnvelope(correlationId, SplitResultDeliveryCommand.ApplyBatch(results))
    }

    private fun compactMakerQuantity(
        result: MatchingResultEnvelope,
        market: Boolean,
        eventCount: Int,
    ): Long? {
        if (result.outcome != MatchingOutcome.MATCHED || result.reason != null || result.effects.size != 2 ||
            result.eventCount != eventCount ||
            result.engineSequenceAfter != result.engineSequenceBefore + eventCount
        ) {
            return null
        }
        val trade = result.events[0] as? TradeExecuted ?: return null
        val taker = result.effects[0]
        val maker = result.effects[1]
        val takerOrder = result.input.order
        val makerOrder = maker.origin.order
        val makerPrice = makerOrder.price ?: return null
        val quantity = trade.quantity
        val makerBefore = maker.beforeQuantity?.value ?: return null
        val makerAfter = maker.afterQuantity?.value ?: return null
        val makerInitial = makerOrder.quantity?.value ?: return null
        if (taker.origin != result.input || taker.beforeQuantity != takerOrder.quantity ||
            makerBefore !in quantity.value..makerInitial || quantity.value == 0L || makerAfter != makerBefore - quantity.value ||
            maker.disposition != makerDisposition(makerAfter) ||
            maker.origin.dispatchSequence >= result.input.dispatchSequence || makerOrder.side == takerOrder.side ||
            makerOrder.orderType != OrderType.LIMIT || makerOrder.timeInForce != TimeInForce.GTC
        ) {
            return null
        }
        if (trade.marketId != result.stream.marketId || trade.engineSequence != result.engineSequenceBefore + 1 ||
            trade.makerOrderId != makerOrder.orderId || trade.takerOrderId != takerOrder.orderId ||
            trade.makerUserId != makerOrder.userId || trade.takerUserId != takerOrder.userId ||
            trade.side != takerOrder.side || trade.price != makerPrice
        ) {
            return null
        }
        if (market) {
            if (takerOrder.orderType != OrderType.MARKET || taker.disposition != MatchingOrderDisposition.MARKET_TERMINATED) return null
            val termination = result.events[1] as? MarketOrderTerminated ?: return null
            val remaining = marketRemaining(takerOrder, quantity, termination.executedQuoteAmount, termination.actualFee) ?: return null
            if (termination.marketId != result.stream.marketId || termination.engineSequence != result.engineSequenceAfter ||
                termination.orderId != takerOrder.orderId || termination.userId != takerOrder.userId ||
                termination.side != takerOrder.side || termination.referencePrice != makerPrice ||
                termination.executedQuantity != quantity || !validCompactTerminationReason(takerOrder.side, termination.reason, remaining)
            ) {
                return null
            }
            if (takerOrder.side == Side.BUY) {
                if (termination.unusedQuoteBudget != Amount(remaining) || termination.remainingQuantity != null ||
                    taker.afterQuantity != null || (makerAfter != 0L && termination.reason != MarketOrderTerminationReason.BUDGET_EXHAUSTED)
                ) {
                    return null
                }
            } else {
                if (termination.remainingQuantity != Quantity(remaining) || termination.unusedQuoteBudget != null ||
                    taker.afterQuantity != termination.remainingQuantity ||
                    quantity.value != minOf(requireNotNull(takerOrder.quantity).value, makerBefore)
                ) {
                    return null
                }
            }
        } else {
            val takerPrice = takerOrder.price ?: return null
            val timeInForce = takerOrder.timeInForce
            val disposition = limitTakerDisposition(timeInForce)
            if (takerOrder.orderType != OrderType.LIMIT || quantity != takerOrder.quantity ||
                taker.disposition != disposition || taker.afterQuantity != Quantity.ZERO ||
                if (takerOrder.side == Side.BUY) makerPrice > takerPrice else makerPrice < takerPrice
            ) {
                return null
            }
            if (timeInForce != TimeInForce.GTC) {
                val termination = result.events[1] as? LimitOrderTerminated ?: return null
                if (termination.marketId != result.stream.marketId || termination.engineSequence != result.engineSequenceAfter ||
                    termination.orderId != takerOrder.orderId || termination.filledQuantity != quantity ||
                    termination.cancelledQuantity != Quantity.ZERO || termination.timeInForce != timeInForce
                ) {
                    return null
                }
            }
        }
        return makerBefore
    }

    private fun limitTakerDisposition(timeInForce: TimeInForce): MatchingOrderDisposition =
        when (timeInForce) {
            TimeInForce.GTC, TimeInForce.GTD -> MatchingOrderDisposition.TERMINAL
            TimeInForce.IOC -> MatchingOrderDisposition.IOC_TERMINATED
            TimeInForce.FOK -> MatchingOrderDisposition.FOK_TERMINATED
        }

    private fun marketRemaining(
        order: OrderAdmissionInput,
        quantity: Quantity,
        quote: Amount,
        fee: Amount,
    ): Long? {
        if (quantity.value == 0L || quote.value == 0L || fee > quote) return null
        return if (order.side == Side.BUY) {
            val budget = order.quoteBudget?.value ?: return null
            if (quote.value > budget || fee.value > budget - quote.value) return null
            budget - quote.value - fee.value
        } else {
            val initial = order.quantity?.value ?: return null
            if (quantity.value > initial) return null
            initial - quantity.value
        }
    }

    private fun validCompactTerminationReason(
        side: Side,
        reason: MarketOrderTerminationReason,
        remaining: Long,
    ): Boolean =
        when (side) {
            Side.BUY -> {
                reason != MarketOrderTerminationReason.QUANTITY_FILLED &&
                    (remaining > 0 || reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED)
            }

            Side.SELL -> {
                reason != MarketOrderTerminationReason.BUDGET_EXHAUSTED &&
                    (remaining == 0L) == (reason == MarketOrderTerminationReason.QUANTITY_FILLED)
            }
        }

    private fun compactTerminationReason(reason: MarketOrderTerminationReason): Int =
        when (reason) {
            MarketOrderTerminationReason.QUANTITY_FILLED -> SplitMarketTerminationReason.SPLIT_QUANTITY_FILLED_VALUE
            MarketOrderTerminationReason.BUDGET_EXHAUSTED -> SplitMarketTerminationReason.SPLIT_BUDGET_EXHAUSTED_VALUE
            MarketOrderTerminationReason.NO_LIQUIDITY -> SplitMarketTerminationReason.SPLIT_NO_LIQUIDITY_VALUE
            MarketOrderTerminationReason.PRICE_PROTECTION -> SplitMarketTerminationReason.SPLIT_PRICE_PROTECTION_VALUE
        }

    private fun readCompactTermination(
        input: CodedInputStream,
        taker: FundsOrderDispatch,
        makerPrice: Price,
        engineAfter: Long,
    ): MarketOrderTerminated {
        val reason =
            when (readCompactUnsigned(input)) {
                SplitMarketTerminationReason.SPLIT_QUANTITY_FILLED_VALUE.toLong() -> MarketOrderTerminationReason.QUANTITY_FILLED
                SplitMarketTerminationReason.SPLIT_BUDGET_EXHAUSTED_VALUE.toLong() -> MarketOrderTerminationReason.BUDGET_EXHAUSTED
                SplitMarketTerminationReason.SPLIT_NO_LIQUIDITY_VALUE.toLong() -> MarketOrderTerminationReason.NO_LIQUIDITY
                SplitMarketTerminationReason.SPLIT_PRICE_PROTECTION_VALUE.toLong() -> MarketOrderTerminationReason.PRICE_PROTECTION
                else -> throw IllegalArgumentException("invalid compact market termination reason")
            }
        val quantity = Quantity(readCompactUnsigned(input))
        val quote = Amount(readCompactUnsigned(input))
        val fee = Amount(readCompactUnsigned(input))
        val order = taker.order
        val remaining = requireNotNull(marketRemaining(order, quantity, quote, fee)) { "invalid compact market totals" }
        require(validCompactTerminationReason(order.side, reason, remaining))
        return MarketOrderTerminated(
            order.marketId,
            engineAfter,
            order.orderId,
            order.userId,
            order.side,
            reason,
            quantity,
            quote,
            fee,
            if (order.side == Side.SELL) Quantity(remaining) else null,
            if (order.side == Side.BUY) Amount(remaining) else null,
            makerPrice,
        )
    }

    private fun isSparseOrigin(
        anchor: FundsOrderDispatch,
        origin: FundsOrderDispatch,
        allowMarket: Boolean,
        allowLimitIoc: Boolean,
        allowLimitFok: Boolean,
    ): Boolean {
        val order = origin.order
        val reservation = origin.reservation
        val market = anchor.context.market
        val feePolicy = anchor.context.feePolicySnapshot
        val sequence = origin.dispatchSequence
        val asset = if (order.side == Side.BUY) market.quoteAssetId else market.baseAssetId
        val common =
            origin.inputContractVersion == 2 && !origin.isCancellation && origin.stream == anchor.stream &&
                origin.context == anchor.context && sequence > 0 && origin.admissionSequence == sequence &&
                origin.marketAdmissionSequence == sequence && order.marketId == anchor.stream.marketId &&
                order.orderId == TradingIdentifiers.order(anchor.stream.fundsLineage, sequence) &&
                reservation.marketId == order.marketId && reservation.orderId == order.orderId &&
                reservation.userId == order.userId && reservation.side == order.side && reservation.assetId == asset &&
                reservation.orderType == order.orderType && reservation.quoteBudget == order.quoteBudget &&
                reservation.limitPrice == order.price &&
                reservation.initialQuantity == order.quantity && reservation.remainingQuantity == order.quantity &&
                reservation.remainingAmount == reservation.reservedAmount && reservation.feePolicySnapshot == feePolicy &&
                reservation.remainingFeeReserveAmount == reservation.initialFeeReserveAmount &&
                reservation.status == OrderReservationStatus.ACTIVE && reservation.feeRemainder.numerator == 0L &&
                reservation.releasedAmount == null
        if (!common) return false
        return if (order.orderType == OrderType.MARKET) {
            allowMarket && market.marketOrderProtectionBps != null && order.timeInForce == TimeInForce.IOC && order.price == null &&
                reservation.initialFeeReserveAmount == Amount.ZERO &&
                if (order.side == Side.BUY) {
                    order.quantity == null && order.quoteBudget == reservation.reservedAmount
                } else {
                    order.quoteBudget == null && order.quantity?.value == reservation.reservedAmount.value
                }
        } else {
            val supportedDuration =
                when (order.timeInForce) {
                    TimeInForce.GTC -> true
                    TimeInForce.IOC -> allowLimitIoc
                    TimeInForce.FOK -> allowLimitFok
                    TimeInForce.GTD -> false
                }
            order.orderType == OrderType.LIMIT && supportedDuration && order.price != null &&
                order.quantity != null && order.quoteBudget == null
        }
    }

    private fun sparseOrigin(
        anchor: FundsOrderDispatch,
        sequence: Long,
        userId: UserId,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        reservedAmount: Amount,
        initialFee: Amount,
        quoteBudget: Amount? = null,
        timeInForce: TimeInForce = TimeInForce.GTC,
    ): FundsOrderDispatch {
        val stream = anchor.stream
        val context = anchor.context
        val orderId = TradingIdentifiers.order(stream.fundsLineage, sequence)
        val asset = if (side == Side.BUY) context.market.quoteAssetId else context.market.baseAssetId
        val orderType = if (price == null) OrderType.MARKET else OrderType.LIMIT
        val duration = if (price == null) TimeInForce.IOC else timeInForce
        val order = OrderAdmissionInput(stream.marketId, orderId, userId, side, orderType, duration, price, quantity, quoteBudget)
        val reservation =
            OrderReservation.restore(
                marketId = stream.marketId,
                orderId = orderId,
                userId = userId,
                side = side,
                assetId = asset,
                limitPrice = price,
                initialQuantity = quantity,
                remainingQuantity = quantity,
                reservedAmount = reservedAmount,
                remainingAmount = reservedAmount,
                feePolicySnapshot = context.feePolicySnapshot,
                initialFeeReserveAmount = initialFee,
                remainingFeeReserveAmount = initialFee,
                status = OrderReservationStatus.ACTIVE,
                orderType = orderType,
                quoteBudget = quoteBudget,
            )
        return FundsOrderDispatch(
            stream,
            dispatchSequence = sequence,
            admissionSequence = sequence,
            marketAdmissionSequence = sequence,
            order = order,
            reservation = reservation,
            context = context,
            inputContractVersion = 2,
        )
    }

    private fun compactCount(count: Int): Boolean = count == MAX_BATCH_ENTRIES || count == MAX_COMPACT_BATCH_ENTRIES

    private fun makerDisposition(after: Long): MatchingOrderDisposition =
        if (after == 0L) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING

    private fun readCompactUnsigned(input: CodedInputStream): Long {
        val start = input.totalBytesRead
        val value = input.readUInt64()
        require(value >= 0 && input.totalBytesRead - start == CodedOutputStream.computeUInt64SizeNoTag(value))
        return value
    }

    private fun addCompactDelta(
        value: Long,
        delta: Long,
    ): Long {
        require(delta >= -value && delta <= Long.MAX_VALUE - value) { "compact result value exceeds range" }
        return value + delta
    }

    fun encodeReply(reply: SplitResultDeliveryReply): ByteArray {
        require(reply.correlationId >= 0 && reply.appliedLogPosition >= 0)
        val builder =
            SplitResultReply
                .newBuilder()
                .setCorrelationId(reply.correlationId)
                .setCode(text(reply.code))
                .setRole(fields.role(reply.role))
                .setLineage(fields.lineage(reply.lineage))
                .setTopologySha256(fingerprint(reply.topologySha256))
                .setAppliedLogPosition(reply.appliedLogPosition)
        reply.ack?.let { builder.ack = ack(it) }
        reply.expectedSequence?.let { builder.expectedSequence = it.also { require(it > 0) } }
        reply.resultIssued?.let { builder.resultIssued = it.also { require(it >= 0) } }
        reply.lifecycle?.let { builder.lifecycle = it.name }
        return frame(REPLY_KIND, builder.build())
    }

    fun decodeReply(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): SplitResultDeliveryReply =
        AdmissionMessageFormat.readValues {
            validate(bytes, offset, length, REPLY_KIND, SplitResultReply.getDescriptor())
            val wire = SplitResultReply.parser().parseFrom(bytes, offset + HEADER_BYTES, length - HEADER_BYTES)
            complete(wire, setOf("ack", "expected_sequence", "result_issued", "lifecycle"))
            require(wire.correlationId >= 0 && wire.appliedLogPosition >= 0)
            SplitResultDeliveryReply(
                wire.correlationId,
                text(wire.code),
                fields.role(wire.role),
                fields.lineage(wire.lineage),
                fingerprint(wire.topologySha256),
                wire.appliedLogPosition,
                if (wire.hasAck()) ack(wire.ack) else null,
                if (wire.hasExpectedSequence()) wire.expectedSequence.also { require(it > 0) } else null,
                if (wire.hasResultIssued()) wire.resultIssued.also { require(it >= 0) } else null,
                if (wire.hasLifecycle()) TradingLifecycle.valueOf(wire.lifecycle) else null,
            )
        }

    private fun result(value: MatchingResultEnvelope): SplitMatchingResult {
        requireResult(value)
        val builder =
            SplitMatchingResult
                .newBuilder()
                .setFormatVersion(value.formatVersion)
                .setStream(stream(value.stream))
                .setResultSequence(value.resultSequence)
                .setInput(fields.dispatch(value.input))
                .setOutcome(SplitMatchingOutcome.valueOf("SPLIT_${value.outcome.name}"))
                .setEngineSequenceBefore(value.engineSequenceBefore)
                .setEngineSequenceAfter(value.engineSequenceAfter)
                .setEventCount(value.eventCount)
        value.reason?.let { reason ->
            builder.reason =
                if (reason == MatchingNotExecutedReason.EXPIRED) {
                    SplitNotExecutedReason.SPLIT_EXPIRED_AT_MATCHING
                } else {
                    SplitNotExecutedReason.valueOf("SPLIT_${reason.name}")
                }
        }
        value.expiredAtEpochMillis?.let { builder.expiredAtEpochMillis = it }
        value.events.forEach { builder.addEvents(event(it)) }
        value.effects.forEach { builder.addEffects(effect(it)) }
        return builder.build()
    }

    private fun result(wire: SplitMatchingResult): MatchingResultEnvelope {
        require(
            wire.hasFormatVersion() && wire.hasStream() && wire.hasResultSequence() && wire.hasInput() &&
                wire.hasOutcome() && wire.hasEngineSequenceBefore() && wire.hasEngineSequenceAfter() && wire.hasEventCount(),
        ) { "missing result SplitMatchingResult field" }
        require(wire.formatVersion == inputContractVersion && wire.eventCount == wire.eventsCount)
        val reason =
            when {
                !wire.hasReason() -> null
                wire.reason == SplitNotExecutedReason.SPLIT_EXPIRED_AT_MATCHING -> MatchingNotExecutedReason.EXPIRED
                else -> MatchingNotExecutedReason.valueOf(wire.reason.name.removePrefix("SPLIT_"))
            }
        val result =
            MatchingResultEnvelope(
                stream(wire.stream),
                wire.resultSequence,
                fields.dispatch(wire.input),
                MatchingOutcome.valueOf(wire.outcome.name.removePrefix("SPLIT_")),
                reason,
                wire.engineSequenceBefore,
                wire.engineSequenceAfter,
                wire.eventsList.map(::event),
                wire.effectsList.map(::effect),
                expiredAtEpochMillis = if (wire.hasExpiredAtEpochMillis()) wire.expiredAtEpochMillis else null,
            )
        requireResult(result)
        return result
    }

    private fun stream(value: MatchingResultStream): SplitResultStream =
        SplitResultStream
            .newBuilder()
            .setMatchingLineage(fields.lineage(value.matchingLineage))
            .setFundsLineage(fields.lineage(value.fundsLineage))
            .setMarketId(text(value.marketId.value))
            .setDirection(SplitResultDirection.SPLIT_MATCHING_TO_FUNDS)
            .setOwnershipEpoch(value.ownershipEpoch)
            .setConfigurationVersion(value.configurationVersion)
            .build()

    private fun stream(wire: SplitResultStream): MatchingResultStream {
        require(
            wire.hasMatchingLineage() && wire.hasFundsLineage() && wire.hasMarketId() && wire.hasDirection() &&
                wire.hasOwnershipEpoch() && wire.hasConfigurationVersion(),
        ) { "missing result SplitResultStream field" }
        require(wire.direction == SplitResultDirection.SPLIT_MATCHING_TO_FUNDS)
        return MatchingResultStream(
            fields.lineage(wire.matchingLineage),
            fields.lineage(wire.fundsLineage),
            MarketId(text(wire.marketId)),
            wire.ownershipEpoch,
            wire.configurationVersion,
        )
    }

    private fun ack(value: MatchingFundsSettledAck): SplitFundsSettledAck {
        require(value.through >= 0)
        requireContext(value.stream, value.context)
        return SplitFundsSettledAck
            .newBuilder()
            .setStream(stream(value.stream))
            .setThrough(value.through)
            .setContext(fields.context(value.context))
            .build()
    }

    private fun ack(wire: SplitFundsSettledAck): MatchingFundsSettledAck {
        complete(wire)
        return MatchingFundsSettledAck(stream(wire.stream), wire.through, fields.context(wire.context)).also {
            require(it.through >= 0)
            requireContext(it.stream, it.context)
        }
    }

    private fun event(value: MatchingEvent): SplitMatchingEvent {
        val builder = SplitMatchingEvent.newBuilder()
        when (value) {
            is TradeExecuted -> {
                builder.trade =
                    SplitTradeExecuted
                        .newBuilder()
                        .setMarketId(text(value.marketId.value))
                        .setEngineSequence(value.engineSequence)
                        .setMakerOrderId(text(value.makerOrderId.value))
                        .setTakerOrderId(text(value.takerOrderId.value))
                        .setMakerUserId(text(value.makerUserId.value))
                        .setTakerUserId(text(value.takerUserId.value))
                        .setSide(WireSide.valueOf(value.side.name))
                        .setPrice(value.price.value)
                        .setQuantity(value.quantity.value)
                        .build()
            }

            is OrderEnteredBook -> {
                builder.entered =
                    SplitOrderEnteredBook
                        .newBuilder()
                        .setMarketId(text(value.marketId.value))
                        .setEngineSequence(value.engineSequence)
                        .setOrderId(text(value.orderId.value))
                        .setUserId(text(value.userId.value))
                        .setSide(WireSide.valueOf(value.side.name))
                        .setPrice(value.price.value)
                        .setRemainingQuantity(value.remainingQuantity.value)
                        .build()
            }

            is OrderCancelled -> {
                require(inputContractVersion == 2)
                builder.cancelled =
                    SplitOrderCancelled
                        .newBuilder()
                        .setMarketId(text(value.marketId.value))
                        .setEngineSequence(value.engineSequence)
                        .setOrderId(text(value.orderId.value))
                        .setUserId(text(value.userId.value))
                        .setRemainingQuantity(value.remainingQuantity.value)
                        .build()
            }

            is OrderCancelRejected -> {
                require(inputContractVersion == 2)
                builder.cancelRejected =
                    SplitOrderCancelRejected
                        .newBuilder()
                        .setMarketId(text(value.marketId.value))
                        .setEngineSequence(value.engineSequence)
                        .setOrderId(text(value.orderId.value))
                        .setUserId(text(value.userId.value))
                        .setReason(text(value.reason))
                        .build()
            }

            is LimitOrderTerminated -> {
                require(inputContractVersion == 2)
                val termination =
                    SplitLimitOrderTerminated
                        .newBuilder()
                        .setMarketId(text(value.marketId.value))
                        .setEngineSequence(value.engineSequence)
                        .setOrderId(text(value.orderId.value))
                        .setFilledQuantity(value.filledQuantity.value)
                        .setCancelledQuantity(value.cancelledQuantity.value)
                        .build()
                if (value is LimitFokTerminated) {
                    builder.limitFokTerminated = termination
                } else {
                    builder.limitIocTerminated = termination
                }
            }

            is MarketOrderTerminated -> {
                builder.marketTerminated =
                    SplitMarketOrderTerminated
                        .newBuilder()
                        .setMarketId(text(value.marketId.value))
                        .setEngineSequence(value.engineSequence)
                        .setOrderId(text(value.orderId.value))
                        .setUserId(text(value.userId.value))
                        .setSide(WireSide.valueOf(value.side.name))
                        .setReason(SplitMarketTerminationReason.valueOf("SPLIT_${value.reason.name}"))
                        .setExecutedQuantity(value.executedQuantity.value)
                        .setExecutedQuoteAmount(value.executedQuoteAmount.value)
                        .setActualFee(value.actualFee.value)
                        .apply {
                            value.remainingQuantity?.let { remainingQuantity = it.value }
                            value.unusedQuoteBudget?.let { unusedQuoteBudget = it.value }
                            value.referencePrice?.let { referencePrice = it.value }
                        }.build()
            }
        }
        return builder.build()
    }

    private fun event(wire: SplitMatchingEvent): MatchingEvent =
        when (wire.bodyCase) {
            SplitMatchingEvent.BodyCase.TRADE -> {
                val event = wire.trade
                require(
                    event.hasMarketId() && event.hasEngineSequence() && event.hasMakerOrderId() && event.hasTakerOrderId() &&
                        event.hasMakerUserId() && event.hasTakerUserId() && event.hasSide() && event.hasPrice() && event.hasQuantity(),
                ) { "missing result SplitTradeExecuted field" }
                TradeExecuted(
                    MarketId(text(event.marketId)),
                    event.engineSequence,
                    OrderId(text(event.makerOrderId)),
                    OrderId(text(event.takerOrderId)),
                    UserId(text(event.makerUserId)),
                    UserId(text(event.takerUserId)),
                    Side.valueOf(event.side.name),
                    Price(event.price),
                    Quantity(event.quantity),
                )
            }

            SplitMatchingEvent.BodyCase.ENTERED -> {
                wire.entered.let {
                    complete(it)
                    OrderEnteredBook(
                        MarketId(text(it.marketId)),
                        it.engineSequence,
                        OrderId(text(it.orderId)),
                        UserId(text(it.userId)),
                        Side.valueOf(it.side.name),
                        Price(it.price),
                        Quantity(it.remainingQuantity),
                    )
                }
            }

            SplitMatchingEvent.BodyCase.CANCELLED -> {
                require(inputContractVersion == 2)
                wire.cancelled.let {
                    complete(it)
                    OrderCancelled(
                        MarketId(text(it.marketId)),
                        it.engineSequence,
                        OrderId(text(it.orderId)),
                        UserId(text(it.userId)),
                        Quantity(it.remainingQuantity),
                    )
                }
            }

            SplitMatchingEvent.BodyCase.CANCEL_REJECTED -> {
                require(inputContractVersion == 2)
                wire.cancelRejected.let {
                    complete(it)
                    OrderCancelRejected(
                        MarketId(text(it.marketId)),
                        it.engineSequence,
                        OrderId(text(it.orderId)),
                        UserId(text(it.userId)),
                        text(it.reason),
                    )
                }
            }

            SplitMatchingEvent.BodyCase.LIMIT_IOC_TERMINATED, SplitMatchingEvent.BodyCase.LIMIT_FOK_TERMINATED -> {
                require(inputContractVersion == 2)
                val isFok = wire.bodyCase == SplitMatchingEvent.BodyCase.LIMIT_FOK_TERMINATED
                val event = if (isFok) wire.limitFokTerminated else wire.limitIocTerminated
                complete(event)
                val marketId = MarketId(text(event.marketId))
                val orderId = OrderId(text(event.orderId))
                val filled = Quantity(event.filledQuantity)
                val cancelled = Quantity(event.cancelledQuantity)
                if (isFok) {
                    LimitFokTerminated(marketId, event.engineSequence, orderId, filled, cancelled)
                } else {
                    LimitIocTerminated(marketId, event.engineSequence, orderId, filled, cancelled)
                }
            }

            SplitMatchingEvent.BodyCase.MARKET_TERMINATED -> {
                val event = wire.marketTerminated
                complete(event, setOf("remaining_quantity", "unused_quote_budget", "reference_price"))
                MarketOrderTerminated(
                    MarketId(text(event.marketId)),
                    event.engineSequence,
                    OrderId(text(event.orderId)),
                    UserId(text(event.userId)),
                    Side.valueOf(event.side.name),
                    MarketOrderTerminationReason.valueOf(event.reason.name.removePrefix("SPLIT_")),
                    Quantity(event.executedQuantity),
                    Amount(event.executedQuoteAmount),
                    Amount(event.actualFee),
                    if (event.hasRemainingQuantity()) Quantity(event.remainingQuantity) else null,
                    if (event.hasUnusedQuoteBudget()) Amount(event.unusedQuoteBudget) else null,
                    if (event.hasReferencePrice()) Price(event.referencePrice) else null,
                )
            }

            else -> {
                throw IllegalArgumentException("missing result event body")
            }
        }

    private fun effect(value: MatchingOrderEffect): SplitMatchingEffect =
        SplitMatchingEffect
            .newBuilder()
            .setOrigin(
                fields.dispatch(value.origin),
            ).apply {
                value.beforeQuantity?.let { beforeQuantity = it.value }
                value.afterQuantity?.let { afterQuantity = it.value }
            }.setDisposition(
                when (value.disposition) {
                    MatchingOrderDisposition.RESTING -> {
                        SplitOrderDisposition.SPLIT_RESTING
                    }

                    MatchingOrderDisposition.TERMINAL -> {
                        SplitOrderDisposition.SPLIT_TERMINAL
                    }

                    MatchingOrderDisposition.NOT_EXECUTED -> {
                        SplitOrderDisposition.SPLIT_ORDER_NOT_EXECUTED
                    }

                    MatchingOrderDisposition.MARKET_TERMINATED -> {
                        SplitOrderDisposition.SPLIT_MARKET_TERMINATED
                    }

                    MatchingOrderDisposition.IOC_TERMINATED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_IOC_TERMINATED
                    }

                    MatchingOrderDisposition.FOK_TERMINATED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_FOK_TERMINATED
                    }

                    MatchingOrderDisposition.CANCELLED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_ORDER_CANCELLED
                    }

                    MatchingOrderDisposition.EXPIRED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_ORDER_EXPIRED
                    }
                },
            ).build()

    private fun effect(wire: SplitMatchingEffect): MatchingOrderEffect {
        require(wire.hasOrigin() && wire.hasDisposition()) { "missing result SplitMatchingEffect field" }
        return MatchingOrderEffect(
            fields.dispatch(wire.origin),
            if (wire.hasBeforeQuantity()) Quantity(wire.beforeQuantity) else null,
            if (wire.hasAfterQuantity()) Quantity(wire.afterQuantity) else null,
            when (wire.disposition) {
                SplitOrderDisposition.SPLIT_RESTING -> {
                    MatchingOrderDisposition.RESTING
                }

                SplitOrderDisposition.SPLIT_TERMINAL -> {
                    MatchingOrderDisposition.TERMINAL
                }

                SplitOrderDisposition.SPLIT_ORDER_NOT_EXECUTED -> {
                    MatchingOrderDisposition.NOT_EXECUTED
                }

                SplitOrderDisposition.SPLIT_MARKET_TERMINATED -> {
                    MatchingOrderDisposition.MARKET_TERMINATED
                }

                SplitOrderDisposition.SPLIT_IOC_TERMINATED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.IOC_TERMINATED
                }

                SplitOrderDisposition.SPLIT_FOK_TERMINATED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.FOK_TERMINATED
                }

                SplitOrderDisposition.SPLIT_ORDER_CANCELLED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.CANCELLED
                }

                SplitOrderDisposition.SPLIT_ORDER_EXPIRED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.EXPIRED
                }

                else -> {
                    throw IllegalArgumentException("unknown result disposition")
                }
            },
        )
    }

    private fun requireResult(value: MatchingResultEnvelope) {
        require(value.formatVersion == inputContractVersion)
        require(value.resultSequence > 0 && value.input.dispatchSequence in 1..value.resultSequence)
        if (inputContractVersion == 1) require(value.input.dispatchSequence == value.resultSequence)
        val expired = value.outcome == MatchingOutcome.EXPIRED || value.reason == MatchingNotExecutedReason.EXPIRED
        if (expired) {
            require(inputContractVersion == 2 && value.input.order.timeInForce == TimeInForce.GTD && !value.input.isCancellation)
            val deadline = requireNotNull(value.input.order.expiresAtEpochMillis)
            require(requireNotNull(value.expiredAtEpochMillis) >= deadline)
        } else {
            require(value.expiredAtEpochMillis == null)
        }
        require(value.eventCount <= MAX_RESULT_EVENTS && value.effects.size <= MAX_RESULT_EVENTS + 1)
        require(value.engineSequenceBefore >= 0 && value.engineSequenceAfter >= value.engineSequenceBefore)
        requireContext(value.stream, value.input.context)
        val dispatchStream = dispatchStream(value.stream)

        fun original(input: FundsOrderDispatch) {
            require(input.inputContractVersion == inputContractVersion)
            require(input.stream == dispatchStream && input.context == value.input.context) { "result original stream or context differs" }
            require(input.order.marketId == dispatchStream.marketId && input.reservation.marketId == dispatchStream.marketId)
            require(input.order.orderId == input.reservation.orderId && input.order.userId == input.reservation.userId)
            require(input.order.side == input.reservation.side && input.context.feePolicySnapshot == input.reservation.feePolicySnapshot)
        }
        original(value.input)
        value.effects.forEach {
            if (it.origin !== value.input) original(it.origin)
            require(!it.origin.isCancellation) { "result effect must contain an admission origin" }
            require(it.disposition != MatchingOrderDisposition.EXPIRED || value.outcome == MatchingOutcome.EXPIRED)
            val before = it.beforeQuantity
            val after = it.afterQuantity
            val initial = it.origin.order.quantity
            if (initial == null) {
                require(before == null && after == null && it.origin.order.orderType == OrderType.MARKET)
            } else {
                require(before != null && after != null && before.value > 0 && before <= initial)
                require(after.value >= 0 && after <= before)
            }
        }
        value.events.forEach {
            require(it.marketId == value.stream.marketId && it.engineSequence > 0)
        }
        if (value.input.isCancellation || value.outcome == MatchingOutcome.EXPIRED) {
            require(inputContractVersion == 2)
            requireCancellationResult(value)
            return
        }
        val effects = value.effects
        require(effects.isNotEmpty() && effects.first().origin == value.input) { "result taker origin differs" }
        if (effects.size == 2) {
            require(effects[0].orderId != effects[1].orderId) { "duplicate result effect" }
        } else if (effects.size > 2) {
            require(effects.mapTo(HashSet(effects.size)) { it.orderId }.size == effects.size) { "duplicate result effect" }
        }
        val fillOrKill = value.input.order.timeInForce == TimeInForce.FOK
        var fokRemaining = if (fillOrKill) requireNotNull(value.input.order.quantity).value else 0L
        value.events.forEach {
            when (it) {
                is TradeExecuted -> {
                    require(it.quantity.value > 0)
                    if (fillOrKill) {
                        require(it.quantity.value <= fokRemaining) { "FOK fills exceed the requested quantity" }
                        fokRemaining -= it.quantity.value
                    }
                }

                is OrderEnteredBook -> {
                    require(it.remainingQuantity.value > 0 && value.input.order.timeInForce != TimeInForce.FOK)
                }

                is LimitOrderTerminated -> {
                    require(inputContractVersion == 2 && it === value.events.last())
                    require(value.input.order.orderType == OrderType.LIMIT && value.input.order.timeInForce == it.timeInForce)
                    require(it.orderId == value.input.order.orderId)
                    val disposition =
                        if (it is LimitFokTerminated) MatchingOrderDisposition.FOK_TERMINATED else MatchingOrderDisposition.IOC_TERMINATED
                    require(effects.first().disposition == disposition)
                    if (it is LimitFokTerminated) {
                        val requested = requireNotNull(value.input.order.quantity)
                        require(it.cancelledQuantity.value == fokRemaining) { "FOK fills differ from the terminal quantity" }
                        require(
                            (it.filledQuantity == requested && it.cancelledQuantity.isZero() && value.events.size > 1) ||
                                (it.filledQuantity.isZero() && it.cancelledQuantity == requested && value.events.size == 1),
                        ) { "FOK result must fill all or cancel all" }
                    }
                }

                is MarketOrderTerminated -> {
                    require(value.input.order.orderType == OrderType.MARKET && it === value.events.last())
                    require(it.orderId == value.input.order.orderId && it.userId == value.input.order.userId)
                    require(value.effects.first().disposition == MatchingOrderDisposition.MARKET_TERMINATED)
                }

                else -> {
                    throw IllegalArgumentException("unsupported result event")
                }
            }
        }
        when (value.outcome) {
            MatchingOutcome.CANCELLED, MatchingOutcome.CANCEL_REJECTED, MatchingOutcome.EXPIRED -> {
                throw IllegalArgumentException("submit input contains a cancellation result")
            }

            MatchingOutcome.NOT_EXECUTED -> {
                require(value.reason != null && value.events.isEmpty() && value.effects.size == 1)
                require(value.engineSequenceAfter == value.engineSequenceBefore)
                val effect = value.effects.single()
                require(effect.disposition == MatchingOrderDisposition.NOT_EXECUTED)
                if (value.reason == MatchingNotExecutedReason.EXPIRED) {
                    require(effect.origin == value.input && effect.beforeQuantity == value.input.order.quantity)
                    require(effect.afterQuantity == effect.beforeQuantity)
                }
            }

            MatchingOutcome.MATCHED -> {
                require(value.reason == null && value.eventCount > 0)
                if (value.input.order.timeInForce == TimeInForce.FOK) {
                    require(value.events.last() is LimitFokTerminated) { "FOK result requires a termination event" }
                }
                // 외부 원문의 범위 오류가 ArithmeticException으로 서비스 소유자 실패 경계를 넘지 않게 한다.
                require(value.eventCount.toLong() <= Long.MAX_VALUE - value.engineSequenceBefore) { "result engine frontier overflows" }
                require(value.engineSequenceAfter == value.engineSequenceBefore + value.eventCount.toLong())
                require(value.effects.size == value.events.count { it is TradeExecuted } + 1)
                value.events.forEachIndexed { index, event ->
                    // index+1은 위에서 검증한 eventCount 이하여서 같은 범위 안에 있다.
                    require(event.engineSequence == value.engineSequenceBefore + index.toLong() + 1)
                }
            }
        }
    }

    /** 취소 사건과 대상 원본의 전송 구조만 대조한다. 금융·매칭 계산은 각 소유자가 검사한다. */
    private fun requireCancellationResult(value: MatchingResultEnvelope) {
        require(value.reason == null && value.eventCount == 1)
        require(value.engineSequenceBefore < Long.MAX_VALUE && value.engineSequenceAfter == value.engineSequenceBefore + 1)
        val event = value.events.single()
        require(event.engineSequence == value.engineSequenceAfter)
        when (value.outcome) {
            MatchingOutcome.EXPIRED -> {
                require(event is OrderCancelled && value.effects.size == 1 && !value.input.isCancellation)
                require(event.orderId == value.input.order.orderId && event.userId == value.input.order.userId)
                val effect = value.effects.single()
                require(effect.origin == value.input && effect.disposition == MatchingOrderDisposition.EXPIRED)
                require(effect.beforeQuantity == event.remainingQuantity && effect.afterQuantity == Quantity.ZERO)
            }

            MatchingOutcome.CANCELLED -> {
                require(event is OrderCancelled && value.effects.size == 1)
                require(event.orderId == value.input.order.orderId && event.userId == value.input.order.userId)
                val effect = value.effects.single()
                val cancel = requireNotNull(value.input.cancel)
                require(cancel.targetInputSequence == effect.origin.dispatchSequence)
                require(effect.origin.copy(dispatchSequence = value.input.dispatchSequence, cancel = cancel) == value.input) {
                    "result cancellation target origin differs"
                }
                require(effect.disposition == MatchingOrderDisposition.CANCELLED)
                require(effect.beforeQuantity == event.remainingQuantity && effect.afterQuantity == Quantity.ZERO)
            }

            MatchingOutcome.CANCEL_REJECTED -> {
                require(event is OrderCancelRejected && value.effects.isEmpty())
                require(event.orderId == value.input.order.orderId && event.userId == value.input.order.userId)
                require(event.reason == "order not found")
            }

            else -> {
                throw IllegalArgumentException("cancellation input contains a submit result")
            }
        }
    }

    private fun requireConsecutiveResults(results: List<MatchingResultEnvelope>) {
        require(inputContractVersion == 2 && results.size in 2..MAX_BATCH_ENTRIES) { "invalid result batch size or contract" }
        val first = results.first()
        for (index in 1 until results.size) {
            val result = results[index]
            require(
                result.stream == first.stream && result.input.context == first.input.context &&
                    result.resultSequence - 1 == results[index - 1].resultSequence,
            ) { "result batch must belong to one stream and advance consecutively" }
        }
    }

    private fun dispatchStream(stream: MatchingResultStream): FundsDispatchStream =
        FundsDispatchStream(
            stream.fundsLineage,
            stream.matchingLineage,
            stream.marketId,
            stream.ownershipEpoch,
            stream.configurationVersion,
        )

    private fun requireContext(
        stream: MatchingResultStream,
        context: TradingMarketContext,
    ) {
        require(stream.marketId == context.market.marketId) { "result market context differs" }
    }

    private fun complete(
        message: Message,
        optional: Set<String> = emptySet(),
    ) {
        require(message.descriptorForType.fields.all { it.name in optional || (!it.isRepeated && message.hasField(it)) }) {
            "missing result ${message.descriptorForType.name} field"
        }
    }

    private fun text(value: String): String = AdmissionMessageFormat.text(value).also { require(it.isNotBlank() && '\u0000' !in it) }

    private fun fingerprint(value: String): String = value.also { require(it.matches(SHA256)) }

    private enum class CompactFormat(
        val plainFlag: Int,
        val compressedFlag: Int,
    ) {
        LIMIT_GTC(10, 11),
        MARKET(12, 13),
        LIMIT_WITH_IOC(14, 15),
        LIMIT_WITH_FOK(16, 17),
        LIMIT_GTC_32(20, 21),
        ;

        val hasImmediateLimitOrders: Boolean get() = this == LIMIT_WITH_IOC || this == LIMIT_WITH_FOK

        companion object {
            fun fromFlags(flags: Int): CompactFormat? =
                when (flags) {
                    10, 11 -> LIMIT_GTC
                    12, 13 -> MARKET
                    14, 15 -> LIMIT_WITH_IOC
                    16, 17 -> LIMIT_WITH_FOK
                    20, 21 -> LIMIT_GTC_32
                    else -> null
                }
        }
    }

    private fun frame(
        kind: Int,
        message: Message,
        compress: Boolean = false,
    ): ByteArray = frame(kind, message.serializedSize, compress, descriptor = message.descriptorForType, writeBody = message::writeTo)

    private inline fun frame(
        kind: Int,
        size: Int,
        compress: Boolean,
        compactFormat: CompactFormat? = null,
        independentSequences: Boolean = false,
        descriptor: Descriptor? = null,
        writeBody: (CodedOutputStream) -> Unit,
    ): ByteArray {
        require(size in 1..MAX_BODY_BYTES) { "result message exceeds frame limit" }
        val frameLength = HEADER_BYTES + size
        val sequenceFlag = if (independentSequences) INDEPENDENT_SEQUENCES_FLAG else 0
        val bytes = if (compress) SplitBatchCompression.rawBuffer(frameLength) else ByteArray(frameLength)
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(SCHEMA.toShort())
            .putShort(inputContractVersion.toShort())
            .putShort(kind.toShort())
            .putShort(((compactFormat?.plainFlag ?: 0) or sequenceFlag).toShort())
            .putInt(size)
        val output = CodedOutputStream.newInstance(bytes, HEADER_BYTES, size)
        writeBody(output)
        output.checkNoSpaceLeft()
        // 기존 Protobuf의 중복·문자열·반복 상한을 송신 시에도 적용한다.
        if (descriptor != null) scan(bytes, HEADER_BYTES, size, descriptor)
        if (!compress) return bytes
        val compressed =
            SplitBatchCompression.compress(bytes, HEADER_BYTES, size, Int.SIZE_BYTES) ?: return bytes.copyOf(frameLength)
        ByteBuffer
            .wrap(compressed)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(
                6,
                ((compactFormat?.compressedFlag ?: LZ4_FLAG) or sequenceFlag).toShort(),
            ).putInt(8, compressed.size - HEADER_BYTES)
            .putInt(HEADER_BYTES, size)
        return compressed
    }

    private fun readCommandBody(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitResultCommand {
        scan(bytes, offset, length, SplitResultCommand.getDescriptor())
        return SplitResultCommand.parser().parseFrom(bytes, offset, length)
    }

    private fun readCompressedBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitResultCommand {
        val plainLength = expandedLength(bytes, offset, length, MAX_BODY_BYTES)
        val plain = SplitBatchCompression.rawBuffer(plainLength)
        SplitBatchCompression.decompress(bytes, offset + Int.SIZE_BYTES, length - Int.SIZE_BYTES, plain, 0, plainLength)
        val command = readCommandBody(plain, 0, plainLength)
        require(command.hasApplyBatch() && command.applyBatch.resultsCount in SplitBatchCompression.MIN_ENTRIES..MAX_BATCH_ENTRIES) {
            "invalid compressed result batch"
        }
        return command
    }

    private fun expandedLength(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        maxBodyBytes: Int,
    ): Int {
        require(inputContractVersion == 2 && length > Int.SIZE_BYTES) { "invalid compressed result body" }
        val plainLength = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN).int
        require(plainLength in length + 1..maxBodyBytes) { "invalid expanded result length" }
        return plainLength
    }

    private fun validate(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
        descriptor: Descriptor,
    ) {
        require(frameFlags(bytes, offset, length, kind) == 0) { "unsupported result flags" }
        scan(bytes, offset + HEADER_BYTES, length - HEADER_BYTES, descriptor)
    }

    private fun frameFlags(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
    ): Int {
        require(offset >= 0 && length in HEADER_BYTES + 1..MAX_MESSAGE_BYTES && offset <= bytes.size - length)
        val header = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        require(
            (header.short.toInt() and 65535) == SCHEMA && (header.short.toInt() and 65535) == inputContractVersion &&
                (header.short.toInt() and 65535) == kind,
        ) { "unsupported result header" }
        val flags = header.short.toInt() and 65535
        require(header.int == length - HEADER_BYTES) { "invalid result body length" }
        return flags
    }

    /** 생성 parser가 목록이나 긴 문자열을 할당하기 전에 크기·중복·타입을 제한한다. */
    private fun scan(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        descriptor: Descriptor,
    ) {
        val input = CodedInputStream.newInstance(bytes, offset, length)
        input.setSizeLimit(MAX_MESSAGE_BYTES)

        fun visit(
            type: Descriptor,
            depth: Int,
        ) {
            require(depth <= 16)
            val counts = IntArray(type.fields.size)
            val oneofs = BooleanArray(type.oneofs.size)
            while (!input.isAtEnd) {
                val tag = input.readTag()
                require(tag != 0)
                val field = requireNotNull(type.findFieldByNumber(WireFormat.getTagFieldNumber(tag))) { "unknown result field" }
                if (type.name == "SplitResultCommand" && field.name == "apply_batch") require(inputContractVersion == 2)
                counts[field.index]++
                if (field.isRepeated) {
                    val maximum =
                        when (field.name) {
                            "results" -> MAX_BATCH_ENTRIES
                            "effects" -> MAX_RESULT_EVENTS + 1
                            else -> MAX_RESULT_EVENTS
                        }
                    require(counts[field.index] <= maximum) { "result repeated field exceeds bound" }
                } else {
                    require(counts[field.index] == 1) { "duplicate result field" }
                    field.containingOneof?.let {
                        require(!oneofs[it.index]) { "duplicate result oneof" }
                        oneofs[it.index] = true
                    }
                }
                val wireType = WireFormat.getTagWireType(tag)
                when (field.javaType) {
                    JavaType.MESSAGE -> {
                        require(wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED)
                        val size = input.readRawVarint32()
                        require(size in 1..MAX_MESSAGE_BYTES)
                        val old = input.pushLimit(size)
                        visit(field.messageType, depth + 1)
                        require(input.bytesUntilLimit == 0)
                        input.popLimit(old)
                    }

                    JavaType.STRING -> {
                        require(wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED)
                        val size = input.readRawVarint32()
                        require(size in 1..AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
                        input.skipRawBytes(size)
                    }

                    JavaType.ENUM -> {
                        require(wireType == WireFormat.WIRETYPE_VARINT)
                        val value =
                            if (inputContractVersion == 1) {
                                input.readEnum()
                            } else {
                                val raw = input.readInt64()
                                require(raw in 1..Int.MAX_VALUE.toLong()) { "result enum exceeds int32" }
                                raw.toInt()
                            }
                        require(value != 0 && field.enumType.findValueByNumber(value) != null) { "unknown result enum" }
                    }

                    JavaType.LONG -> {
                        if (field.type == FieldDescriptor.Type.FIXED64) {
                            require(wireType == WireFormat.WIRETYPE_FIXED64)
                            input.readFixed64()
                        } else {
                            require(wireType == WireFormat.WIRETYPE_VARINT)
                            input.readInt64()
                        }
                    }

                    JavaType.INT, JavaType.BOOLEAN -> {
                        require(wireType == WireFormat.WIRETYPE_VARINT)
                        val value = input.readInt64()
                        if (field.javaType == JavaType.BOOLEAN) {
                            require(value == 0L || value == 1L)
                        } else {
                            require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                        }
                    }

                    else -> {
                        throw IllegalArgumentException("unsupported result field type")
                    }
                }
            }
        }
        visit(descriptor, 0)
    }

    companion object {
        const val HEADER_BYTES = 12
        const val MAX_MESSAGE_BYTES = 2 * 1_024 * 1_024 - 32
        const val MAX_BODY_BYTES = MAX_MESSAGE_BYTES - HEADER_BYTES
        const val MAX_BATCH_ENTRIES = 64
        const val MAX_COMPACT_BATCH_ENTRIES = 96
        const val COMPACT_GTC_32_ENTRIES = 32
        const val MAX_RESULT_EVENTS = 16_384
        private const val SCHEMA = 89
        private const val COMMAND_KIND = 1
        private const val REPLY_KIND = 2
        private const val LZ4_FLAG = 3
        private const val INDEPENDENT_SEQUENCES_FLAG = 0x20
        private const val MARKET_ORIGIN_OFFSET = 2
        private const val LIMIT_IOC_ORIGIN_OFFSET = 4
        private const val LIMIT_FOK_ORIGIN_OFFSET = 6
        private const val MAX_COMPACT_BODY_BYTES = 72 * 1_024
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val sizingContracts =
            arrayOf(
                lazy { validateSizingContract(1) },
                lazy { validateSizingContract(2) },
            )

        /**
         * 논리 charge는 모든 원본을 각각 센다. 문자열 본문은 wire에서도 한 번씩이며,
         * 원본별 varint/정책/중첩 초과분256, effect32, event32, root/header1024를 더한다.
         * 기본1MiB/1024사건은1,377,824바이트다. 원본 최대크기를 다시 곱하지 않는다.
         */
        fun maximumResultFrameBytes(
            maxLogicalBytes: Long,
            maxEvents: Int,
            inputContractVersion: Int = 1,
        ): Long {
            require(maxLogicalBytes > 0 && maxEvents in 1..MAX_RESULT_EVENTS)
            verifySizingContract(inputContractVersion)
            val effects = Math.addExact(maxEvents.toLong(), 1)
            var bytes = Math.addExact(maxLogicalBytes, Math.multiplyExact(256L, Math.addExact(1, effects)))
            bytes = Math.addExact(bytes, Math.multiplyExact(32L, effects))
            bytes = Math.addExact(bytes, Math.multiplyExact(32L, maxEvents.toLong()))
            return Math.addExact(bytes, 1_024L)
        }

        fun upperBound(
            maxLogicalBytes: Long,
            maxEvents: Int,
            inputContractVersion: Int = 1,
        ): Long = maximumResultFrameBytes(maxLogicalBytes, maxEvents, inputContractVersion)

        /** descriptor가 바뀌면 기존 charge와의 상계 증명을 조용히 재사용하지 않는다. */
        fun verifySizingContract(inputContractVersion: Int = 1) {
            require(inputContractVersion in 1..2)
            // descriptor는 실행 중 바뀌지 않으므로 profile마다 한 번 검증하고 산술 상계만 반복한다.
            sizingContracts[inputContractVersion - 1].value
        }

        private fun validateSizingContract(inputContractVersion: Int) {
            fun included(field: FieldDescriptor): Boolean =
                inputContractVersion == 2 ||
                    when (field.containingType) {
                        SplitDispatch.getDescriptor() -> field.number < 9
                        SplitOrderInput.getDescriptor() -> field.number < 10
                        else -> true
                    }

            fun maximum(message: Message): Message {
                val builder = message.toBuilder()
                for (field in message.descriptorForType.fields.filter(::included)) {
                    check(!field.isRepeated)
                    val value: Any =
                        when (field.javaType) {
                            JavaType.INT -> {
                                -1
                            }

                            JavaType.LONG -> {
                                -1L
                            }

                            JavaType.STRING -> {
                                // 취소 ID는 writer/reader가 lineage·순번으로 대조하는 고정40자 파생값이다.
                                val size = if (field.containingType.name == "SplitCancellation" && field.name == "cancel_id") 40 else 256
                                "x".repeat(size)
                            }

                            JavaType.ENUM -> {
                                field.enumType.values.maxBy { it.number }
                            }

                            JavaType.MESSAGE -> {
                                maximum(builder.newBuilderForField(field).build())
                            }

                            else -> {
                                error("unsupported result sizing field ${field.name}")
                            }
                        }
                    builder.setField(field, value)
                }
                return builder.build()
            }

            fun strings(type: Descriptor): Int =
                type.fields.filter(::included).sumOf {
                    when (it.javaType) {
                        JavaType.STRING -> 1
                        JavaType.MESSAGE -> strings(it.messageType)
                        else -> 0
                    }
                }
            val dispatch = maximum(SplitDispatch.getDefaultInstance())
            // FundsDispatchCharge의 고정245 + 길이12×4. wire에는 문자열11개, charge에는 원본ID 한 번이 더 있다.
            if (inputContractVersion == 1) {
                check(strings(dispatch.descriptorForType) == 11)
                check(dispatch.serializedSize - 11 * 256 - (293 + 72) <= 256)
            } else {
                // v2의 추가96바이트가 취소 ID·요청·대상 순번을, 별도 문자열이 요청 사용자를 센다.
                check(strings(dispatch.descriptorForType) == 13)
                check(dispatch.serializedSize - 12 * 256 - (293 + 96 + 72) <= 256)
            }
            val trade = maximum(SplitTradeExecuted.getDefaultInstance()) as SplitTradeExecuted
            val entered = maximum(SplitOrderEnteredBook.getDefaultInstance()) as SplitOrderEnteredBook
            check(strings(trade.descriptorForType) == 5 && strings(entered.descriptorForType) == 3)
            // 사건의 oneof와 반복 wrapper는 최대 각각4바이트로 함께 센다.
            check(trade.serializedSize - 5 * 256 + 8 - (36 + 5 * 4) <= 32)
            check(entered.serializedSize - 3 * 256 + 8 - (32 + 3 * 4) <= 32)
            val terminated = maximum(SplitMarketOrderTerminated.getDefaultInstance())
            check(strings(terminated.descriptorForType) == 3)
            check(terminated.serializedSize - 3 * 256 + 8 - (88 + 3 * 4) <= 32)
            if (inputContractVersion == 2) {
                val limitTerminated = maximum(SplitLimitOrderTerminated.getDefaultInstance())
                check(strings(limitTerminated.descriptorForType) == 2)
                check(limitTerminated.serializedSize - 2 * 256 + 8 - (24 + 2 * 4) <= 32)
                val cancelled = maximum(SplitOrderCancelled.getDefaultInstance())
                val rejected = maximum(SplitOrderCancelRejected.getDefaultInstance())
                check(strings(cancelled.descriptorForType) == 3 && strings(rejected.descriptorForType) == 4)
                check(cancelled.serializedSize - 3 * 256 + 8 - (20 + 3 * 4) <= 32)
                check(rejected.serializedSize - 4 * 256 + 8 - (12 + 4 * 4) <= 32)
            }
            val effect = maximum(SplitMatchingEffect.getDefaultInstance())
            check(effect.serializedSize - dispatch.serializedSize + 4 - 20 <= 32)
            val rootFields = SplitMatchingResult.getDescriptor().fields
            check(
                rootFields.map { it.name } ==
                    listOf(
                        "format_version",
                        "stream",
                        "result_sequence",
                        "input",
                        "outcome",
                        "reason",
                        "engine_sequence_before",
                        "engine_sequence_after",
                        "event_count",
                        "events",
                        "effects",
                        "expired_at_epoch_millis",
                    ),
            )
            check(rootFields.all { it.number < 16 })
            val stream = maximum(SplitResultStream.getDefaultInstance())
            // root는 최대 stream(태그·길이 포함), 스칼라9개, input wrapper, command/correlation/header로도1024 미만이다.
            check(stream.serializedSize + 4 + 9 * 11 + 4 + 4 + 11 + HEADER_BYTES <= 1_024)
        }
    }
}
