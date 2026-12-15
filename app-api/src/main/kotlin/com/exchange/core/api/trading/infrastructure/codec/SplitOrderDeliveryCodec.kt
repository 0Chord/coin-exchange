package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitAppliedAck
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelCode
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelIntent
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelReceipt
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancellation
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDirection
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchStream
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitFeePolicy
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitInputKind
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitLineage
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketActivation
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketContext
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketSettlementProgress
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderInput
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitRequestToken
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitReservation
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitReservationStatus
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitRole
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.ReservationRequirement
import com.exchange.core.order.reservation.ReservedLimitOrder
import com.exchange.core.order.reservation.ReservedMarketBuy
import com.exchange.core.order.reservation.ReservedMarketSell
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import com.google.protobuf.WireFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand as WireControl
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingReply as WireControlReply
import com.exchange.core.api.trading.infrastructure.codec.generated.FeeTier as WireFeeTier
import com.exchange.core.api.trading.infrastructure.codec.generated.OrderType as WireOrderType
import com.exchange.core.api.trading.infrastructure.codec.generated.ProductType as WireProductType
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide
import com.exchange.core.api.trading.infrastructure.codec.generated.TimeInForce as WireTimeInForce

internal sealed interface SplitOrderDeliveryCommand {
    data object DescribePeer : SplitOrderDeliveryCommand

    data class InitializeRole(
        val topologySha256: String,
    ) : SplitOrderDeliveryCommand

    data class ActivateMarkets(
        val previousTopologySha256: String,
        val nextTopologySha256: String,
    ) : SplitOrderDeliveryCommand

    data class Control(
        val command: BoundedTradingCommand,
    ) : SplitOrderDeliveryCommand

    data class ControlBatch(
        val commands: List<BoundedCommandEnvelope>,
        val batchAcceptedReplies: Boolean = false,
        val includeSettlementProgress: Boolean = false,
    ) : SplitOrderDeliveryCommand

    data class Apply(
        val input: FundsOrderDispatch,
    ) : SplitOrderDeliveryCommand

    data class ApplyBatch(
        val inputs: List<FundsOrderDispatch>,
    ) : SplitOrderDeliveryCommand

    data class Cancel(
        val token: RequestToken,
        val intent: CancelIntent,
    ) : SplitOrderDeliveryCommand

    data class RecordAck(
        val ack: FundsMatchingAppliedAck,
    ) : SplitOrderDeliveryCommand
}

internal data class SplitOrderDeliveryEnvelope(
    val correlationId: Long,
    val command: SplitOrderDeliveryCommand,
)

internal data class AdmissionSettlementProgress(
    val marketId: MarketId,
    val settledThrough: Long,
)

internal data class SplitOrderDeliveryReply(
    val correlationId: Long,
    val code: String,
    val role: TradingServiceRole,
    val lineage: ClusterLineage,
    val topologySha256: String,
    val appliedLogPosition: Long,
    val ack: FundsMatchingAppliedAck? = null,
    val expectedSequence: Long? = null,
    val control: BoundedTradingReply? = null,
    val lifecycle: String? = null,
    val cancellation: CancelReceipt? = null,
    val settlementProgress: AdmissionSettlementProgress? = null,
    val preparedActivationSha256: String? = null,
)

/** 고정한 입력 계약에 맞는 schema88 프레임만 읽고 쓴다. 기존 통합 v2/v3 계약은 유지한다. */
internal class SplitOrderDeliveryCodec(
    private val inputContractVersion: Int = 1,
) {
    private val bounded = BoundedTradingCodec()
    private var sharedAdmissionRequests = false

    constructor(inputContractVersion: Int, sharedAdmissionRequests: Boolean) : this(inputContractVersion) {
        require(!sharedAdmissionRequests || inputContractVersion == 2) { "common admission batches require contract 2" }
        this.sharedAdmissionRequests = sharedAdmissionRequests
    }

    init {
        require(inputContractVersion in 1..2) { "unsupported split input contract" }
    }

    fun encode(
        correlationId: Long,
        command: SplitOrderDeliveryCommand,
    ): ByteArray {
        require(correlationId >= 0) { "negative split correlation" }
        if (command is SplitOrderDeliveryCommand.ControlBatch) {
            return encodeSharedAdmissionCommands(
                correlationId,
                command.commands,
                MAX_SHARED_ADMISSION_BYTES,
                command.batchAcceptedReplies,
                command.includeSettlementProgress,
                compactGtc64 = command.commands.size == COMPACT_GTC_ADMISSION_ENTRIES,
            ) ?: throw IllegalArgumentException("admission batch cannot use the common input format")
        }
        val builder = SplitDeliveryCommand.newBuilder().setCorrelationId(correlationId)
        when (command) {
            SplitOrderDeliveryCommand.DescribePeer -> {
                builder.describePeer = true
            }

            is SplitOrderDeliveryCommand.InitializeRole -> {
                builder.initializeTopologySha256 = fingerprint(command.topologySha256)
            }

            is SplitOrderDeliveryCommand.ActivateMarkets -> {
                require(inputContractVersion == 2)
                builder.activateMarkets =
                    SplitMarketActivation
                        .newBuilder()
                        .setPreviousTopologySha256(fingerprint(command.previousTopologySha256))
                        .setNextTopologySha256(fingerprint(command.nextTopologySha256))
                        .build()
            }

            is SplitOrderDeliveryCommand.Control -> {
                allowedControl(command.command)
                val wire = bounded.encodeCommandBody(correlationId, command.command)
                bounded.decodeCommandBody(wire)
                if (inputContractVersion == 2) {
                    val bytes = wire.toByteArray()
                    scanContractFields(bytes, 0, bytes.size, WireControl.getDescriptor())
                }
                if (inputContractVersion == 1) known(wire)
                builder.control = wire
            }

            is SplitOrderDeliveryCommand.ControlBatch -> {
                error("common admission batch was encoded separately")
            }

            is SplitOrderDeliveryCommand.Apply -> {
                builder.apply = dispatch(command.input)
            }

            is SplitOrderDeliveryCommand.ApplyBatch -> {
                requireDispatchBatch(command.inputs)
                builder.applyBatch = SplitDispatchBatch.newBuilder().addAllEntries(command.inputs.map(::dispatch)).build()
            }

            is SplitOrderDeliveryCommand.RecordAck -> {
                builder.recordAck = ack(command.ack)
            }

            is SplitOrderDeliveryCommand.Cancel -> {
                require(inputContractVersion == 2) { "cancellation requires wire contract 2" }
                builder.cancel =
                    SplitCancelCommand
                        .newBuilder()
                        .setToken(token(command.token))
                        .setIntent(
                            SplitCancelIntent
                                .newBuilder()
                                .setMarketId(text(command.intent.marketId.value))
                                .setTargetOrderId(text(command.intent.targetOrderId.value))
                                .setExpectedConfigurationVersion(command.intent.expectedConfigurationVersion),
                        ).build()
            }
        }
        return frame(COMMAND_KIND, builder.build())
    }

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

    private fun encodeSharedAdmissionCommands(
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
        val seed = encode(firstCorrelation, SplitOrderDeliveryCommand.Control(first))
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
            val user = text(token.userId.value)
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

    private fun sharedAdmissionVersion(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        // 보관된 입력은 송신 옵션과 무관하게 같은 계약의 Archive 재생에서도 읽는다.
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
    private fun decodeSharedAdmissionBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        version: Int,
    ): SplitOrderDeliveryEnvelope {
        require(length in HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES..MAX_SHARED_ADMISSION_BYTES)
        validate(bytes, offset, length, COMMAND_KIND, version)
        val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val compactGtc64 = version == COMPACT_GTC_ADMISSION_REQUEST_VERSION
        val count = prefix.get().toInt() and 255
        val expectedCount = if (compactGtc64) COMPACT_GTC_ADMISSION_ENTRIES else MAX_SHARED_ADMISSION_ENTRIES
        require(count == expectedCount)
        val seedLength = prefix.short.toInt() and 65_535
        require(seedLength in HEADER_BYTES + 1..prefix.remaining())
        validate(bytes, prefix.position(), seedLength, COMMAND_KIND)
        val first = decode(bytes, prefix.position(), seedLength)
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
                    val delta = readRowSequence(input)
                    require(delta <= Long.MAX_VALUE - previousCorrelation) { "admission batch correlation overflows" }
                    previousCorrelation + delta
                } else {
                    input.readFixed64()
                }
            require(correlation > previousCorrelation) { "admission batch correlations must increase" }
            val user = UserId(readRowText(input, bytes, rowsOffset, offset + length))
            val token =
                if (compactGtc64) {
                    val channel = readRowUnsigned(input)
                    require(channel <= Int.MAX_VALUE)
                    RequestToken(user, channel.toInt(), readRowSequence(input), readRowSequence(input))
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

    fun decode(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): SplitOrderDeliveryEnvelope =
        AdmissionMessageFormat.readValues {
            val sharedVersion = sharedAdmissionVersion(bytes, offset, length)
            if (sharedVersion != 0) {
                return@readValues decodeSharedAdmissionBatch(bytes, offset, length, sharedVersion)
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
                return@readValues decodeCompactDispatch(bytes, offset, length, COMPACT_MARKET_DISPATCH_VERSION)
            }
            if (encodedBatchKind == (COMPACT_LIMIT_DISPATCH_VERSION ushr Byte.SIZE_BITS)) {
                // 입력 계약 2의 디코더는 기존 프레임과 지정가 묶음 프레임을 모두 읽는다.
                return@readValues decodeCompactDispatch(bytes, offset, length, COMPACT_LIMIT_DISPATCH_VERSION)
            }
            val compressed = encodedBatchKind == (COMPRESSED_BATCH_VERSION ushr Byte.SIZE_BITS)
            val version = if (compressed) COMPRESSED_BATCH_VERSION else inputContractVersion
            validate(bytes, offset, length, COMMAND_KIND, version)
            val bodyOffset = offset + HEADER_BYTES
            val bodyLength = length - HEADER_BYTES
            val wire =
                if (compressed) {
                    readCompressedDispatchBatch(bytes, bodyOffset, bodyLength)
                } else {
                    readCommandBody(bytes, bodyOffset, bodyLength)
                }
            if (inputContractVersion == 1) known(wire)
            require(wire.hasCorrelationId() && wire.correlationId >= 0) { "missing or negative split correlation" }
            val command =
                when (wire.bodyCase) {
                    SplitDeliveryCommand.BodyCase.DESCRIBE_PEER -> {
                        require(wire.describePeer)
                        SplitOrderDeliveryCommand.DescribePeer
                    }

                    SplitDeliveryCommand.BodyCase.INITIALIZE_TOPOLOGY_SHA256 -> {
                        SplitOrderDeliveryCommand.InitializeRole(fingerprint(wire.initializeTopologySha256))
                    }

                    SplitDeliveryCommand.BodyCase.ACTIVATE_MARKETS -> {
                        require(inputContractVersion == 2)
                        complete(wire.activateMarkets)
                        SplitOrderDeliveryCommand.ActivateMarkets(
                            fingerprint(wire.activateMarkets.previousTopologySha256),
                            fingerprint(wire.activateMarkets.nextTopologySha256),
                        )
                    }

                    SplitDeliveryCommand.BodyCase.CONTROL -> {
                        val control = bounded.decodeCommandBody(wire.control)
                        require(control.correlationId == wire.correlationId) { "nested control correlation differs" }
                        allowedControl(control.command)
                        SplitOrderDeliveryCommand.Control(control.command)
                    }

                    SplitDeliveryCommand.BodyCase.APPLY -> {
                        SplitOrderDeliveryCommand.Apply(dispatch(wire.apply))
                    }

                    SplitDeliveryCommand.BodyCase.APPLY_BATCH -> {
                        val inputs = wire.applyBatch.entriesList.map(::dispatch)
                        requireDispatchBatch(inputs)
                        SplitOrderDeliveryCommand.ApplyBatch(inputs)
                    }

                    SplitDeliveryCommand.BodyCase.RECORD_ACK -> {
                        SplitOrderDeliveryCommand.RecordAck(ack(wire.recordAck))
                    }

                    SplitDeliveryCommand.BodyCase.CANCEL -> {
                        require(inputContractVersion == 2)
                        complete(wire.cancel)
                        complete(wire.cancel.intent)
                        SplitOrderDeliveryCommand.Cancel(
                            token(wire.cancel.token),
                            CancelIntent(
                                MarketId(text(wire.cancel.intent.marketId)),
                                OrderId(text(wire.cancel.intent.targetOrderId)),
                                wire.cancel.intent.expectedConfigurationVersion,
                            ),
                        )
                    }

                    else -> {
                        throw AdmissionMessageException("split command body missing")
                    }
                }
            SplitOrderDeliveryEnvelope(wire.correlationId, command)
        }

    /** 요청한 세션에는 공통 메타데이터를 한 번 보내고 개별 접수 응답을 이어 쓴다. */
    fun encodeAcceptedReplies(
        replies: List<SplitOrderDeliveryReply>,
        settlementProgress: AdmissionSettlementProgress? = null,
    ): ByteArray? {
        if (inputContractVersion != 2 || replies.size != MAX_SHARED_ADMISSION_ENTRIES) return null
        val first = replies.first()
        if (first.role != TradingServiceRole.FUNDS || first.lifecycle == null ||
            first.ack != null || first.expectedSequence != null || first.cancellation != null || first.settlementProgress != null
        ) {
            return null
        }
        val commonCode = if (settlementProgress == null) AdmissionCode.ACCEPTED.name else ADMISSION_BATCH_CODE
        val common = first.copy(correlationId = 0, code = commonCode, control = null)
        val header = encodeReply(common)
        var size = HEADER_BYTES + Short.SIZE_BYTES + header.size
        val market = settlementProgress?.let { text(it.marketId.value) }
        if (market != null) {
            require(checkNotNull(settlementProgress).settledThrough >= 0)
            size += CodedOutputStream.computeStringSizeNoTag(market) + Long.SIZE_BYTES + Int.SIZE_BYTES
        }
        var previous = 0L
        var retryRows = 0
        for ((index, reply) in replies.withIndex()) {
            val control = reply.control ?: return null
            val receipt = control.admission
            if (reply.correlationId <= previous || reply.role != common.role || reply.lineage != common.lineage ||
                reply.appliedLogPosition != common.appliedLogPosition || reply.topologySha256 != common.topologySha256 ||
                reply.lifecycle != common.lifecycle || reply.ack != null || reply.expectedSequence != null ||
                reply.cancellation != null || reply.settlementProgress != null ||
                control.correlationId != reply.correlationId || control.code != reply.code ||
                control.appliedLogPosition != reply.appliedLogPosition ||
                control.lineage != reply.lineage || control.epoch != null || control.retiredThrough != null ||
                control.markets.isNotEmpty() ||
                control.lifecycle != null || control.lastAdmissionSequence != null || control.funding != null
            ) {
                return null
            }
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
        return ByteArray(size).also { bytes ->
            val prefix = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            prefix.putShort((size - HEADER_BYTES).toShort())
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
    }

    fun decodeReplies(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): List<SplitOrderDeliveryReply> =
        AdmissionMessageFormat.readValues {
            if (inputContractVersion != 2 || offset < 0 || length < HEADER_BYTES || offset > bytes.size - length) {
                return@readValues listOf(decodeReply(bytes, offset, length))
            }
            val version =
                ByteBuffer
                    .wrap(bytes, offset + VERSION_OFFSET, Short.SIZE_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .short
                    .toInt()
            if (version != BATCHED_ACK_REPLY_VERSION && version != SETTLEMENT_PROGRESS_REPLY_VERSION) {
                return@readValues listOf(decodeReply(bytes, offset, length))
            }
            validate(bytes, offset, length, REPLY_KIND, version)
            require(length > HEADER_BYTES + Short.SIZE_BYTES)
            val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val metadataLength = prefix.short.toInt() and 65_535
            require(metadataLength in HEADER_BYTES + 1..prefix.remaining())
            val common = decodeReply(bytes, prefix.position(), metadataLength)
            val expectedCode = if (version == SETTLEMENT_PROGRESS_REPLY_VERSION) ADMISSION_BATCH_CODE else AdmissionCode.ACCEPTED.name
            require(common.correlationId == 0L && common.code == expectedCode && common.role == TradingServiceRole.FUNDS)
            require(common.ack == null && common.expectedSequence == null && common.control == null && common.lifecycle != null)
            require(common.cancellation == null)
            val rowsOffset = prefix.position() + metadataLength
            val input = CodedInputStream.newInstance(bytes, rowsOffset, offset + length - rowsOffset)
            val progress =
                if (version == SETTLEMENT_PROGRESS_REPLY_VERSION) {
                    val market = MarketId(readRowText(input, bytes, rowsOffset, offset + length))
                    val settledThrough = input.readFixed64()
                    require(settledThrough >= 0)
                    AdmissionSettlementProgress(market, settledThrough)
                } else {
                    null
                }
            // 32행 고정이므로 각 비트가 정확히 한 행의 재시도 여부를 나타낸다.
            val retryRows = if (progress != null) input.readFixed32() else 0
            var previous = 0L
            val replies =
                List(MAX_SHARED_ADMISSION_ENTRIES) { index ->
                    val correlation = readRowSequence(input)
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
                                OrderId(readRowText(input, bytes, rowsOffset, offset + length)),
                                readRowSequence(input),
                                readRowSequence(input),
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
            replies
        }

    private fun readRowSequence(input: CodedInputStream): Long = readRowUnsigned(input).also { require(it > 0) }

    private fun readRowUnsigned(input: CodedInputStream): Long {
        val start = input.totalBytesRead
        val value = input.readUInt64()
        require(value >= 0 && input.totalBytesRead - start == CodedOutputStream.computeUInt64SizeNoTag(value))
        return value
    }

    private fun readRowText(
        input: CodedInputStream,
        bytes: ByteArray,
        start: Int,
        end: Int,
    ): String {
        val offset = start + input.totalBytesRead
        require(offset < end)
        val low = bytes[offset].toInt() and 255
        val size =
            if (low < 128) {
                low
            } else {
                require(offset + 1 < end)
                val high = bytes[offset + 1].toInt() and 255
                require(high in 1..2)
                (low and 127) + (high shl 7)
            }
        require(size in 1..AdmissionMessageFormat.MAX_IDENTIFIER_LENGTH)
        return text(input.readStringRequireUtf8())
    }

    fun encodeReply(reply: SplitOrderDeliveryReply): ByteArray {
        require(reply.correlationId >= 0 && reply.appliedLogPosition >= 0 && reply.settlementProgress == null)
        val builder =
            SplitDeliveryReply
                .newBuilder()
                .setCorrelationId(reply.correlationId)
                .setCode(text(reply.code))
                .setRole(role(reply.role))
                .setLineage(lineage(reply.lineage))
                .setTopologySha256(fingerprint(reply.topologySha256))
                .setAppliedLogPosition(reply.appliedLogPosition)
        reply.ack?.let { builder.ack = ack(it) }
        reply.expectedSequence?.let {
            require(it > 0)
            builder.expectedSequence = it
        }
        val control = reply.control
        if (control != null) {
            require(control.correlationId == reply.correlationId) { "nested control correlation differs" }
            require(control.markets.size <= MAX_MARKETS)
            val wire = bounded.encodeResponseBody(control)
            bounded.decodeResponseBody(wire)
            if (inputContractVersion == 2) {
                val bytes = wire.toByteArray()
                scanContractFields(bytes, 0, bytes.size, WireControlReply.getDescriptor())
            }
            if (inputContractVersion == 1) known(wire)
            builder.control = wire
            // 정산 순번은 분리 실행의 응답에만 실어 기존 통합 제어 스키마를 유지한다.
            if (control.markets.any { it.dispatchIssued != null }) {
                require(inputContractVersion == 2)
                require(reply.role == TradingServiceRole.FUNDS && reply.code == "PROGRESS" && control.code == "PROGRESS")
                for (market in control.markets) {
                    val issued = requireNotNull(market.dispatchIssued)
                    val settledResult = requireNotNull(market.settledResultThrough)
                    val settledDispatch = market.settledDispatchThrough ?: settledResult
                    require(settledDispatch in 0..minOf(issued, settledResult)) { "settled dispatch exceeds its frontier" }
                    val progress =
                        SplitMarketSettlementProgress
                            .newBuilder()
                            .setMarketId(text(market.marketId))
                            .setDispatchIssued(issued)
                            .setSettledResultThrough(settledResult)
                    if (settledResult != settledDispatch) progress.settledDispatchThrough = settledDispatch
                    builder.addSettlementProgress(progress)
                }
            }
        }
        reply.lifecycle?.let { builder.lifecycle = TradingLifecycle.valueOf(it).name }
        reply.preparedActivationSha256?.let {
            require(inputContractVersion == 2 && reply.code == "DESCRIBED")
            builder.preparedActivationSha256 = fingerprint(it)
        }
        reply.cancellation?.let {
            require(inputContractVersion == 2) { "cancellation receipt requires wire contract 2" }
            builder.cancellation = receipt(it)
        }
        return frame(REPLY_KIND, builder.build())
    }

    fun decodeReply(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): SplitOrderDeliveryReply =
        AdmissionMessageFormat.readValues {
            validate(bytes, offset, length, REPLY_KIND)
            scanContractFields(bytes, offset + HEADER_BYTES, length - HEADER_BYTES, SplitDeliveryReply.getDescriptor())
            val wire = SplitDeliveryReply.parser().parseFrom(bytes, offset + HEADER_BYTES, length - HEADER_BYTES)
            if (inputContractVersion == 1) known(wire)
            complete(
                wire,
                setOf(
                    "ack",
                    "expected_sequence",
                    "control",
                    "lifecycle",
                    "cancellation",
                    "settlement_progress",
                    "prepared_activation_sha256",
                ),
            )
            require(!wire.hasPreparedActivationSha256() || (inputContractVersion == 2 && wire.code == "DESCRIBED"))
            require(wire.correlationId >= 0 && wire.appliedLogPosition >= 0)
            val replyRole = role(wire.role)
            SplitOrderDeliveryReply(
                wire.correlationId,
                text(wire.code),
                replyRole,
                lineage(wire.lineage),
                fingerprint(wire.topologySha256),
                wire.appliedLogPosition,
                if (wire.hasAck()) ack(wire.ack) else null,
                if (wire.hasExpectedSequence()) wire.expectedSequence.also { require(it > 0) } else null,
                decodeControlReply(wire, replyRole),
                if (wire.hasLifecycle()) TradingLifecycle.valueOf(wire.lifecycle).name else null,
                if (wire.hasCancellation()) receipt(wire.cancellation) else null,
                preparedActivationSha256 = if (wire.hasPreparedActivationSha256()) fingerprint(wire.preparedActivationSha256) else null,
            )
        }

    private fun decodeControlReply(
        wire: SplitDeliveryReply,
        replyRole: TradingServiceRole,
    ): BoundedTradingReply? {
        if (!wire.hasControl()) {
            require(wire.settlementProgressCount == 0)
            return null
        }
        require(wire.control.marketsCount <= MAX_MARKETS)
        val control = bounded.decodeResponseBody(wire.control)
        require(control.correlationId == wire.correlationId) { "nested control correlation differs" }
        if (wire.settlementProgressCount == 0) return control
        require(replyRole == TradingServiceRole.FUNDS && wire.code == "PROGRESS" && control.code == "PROGRESS")
        require(wire.settlementProgressCount == control.markets.size)
        val markets =
            control.markets.zip(wire.settlementProgressList) { market, settled ->
                complete(settled, setOf("settled_dispatch_through"))
                require(market.marketId == settled.marketId)
                val settledDispatch =
                    if (settled.hasSettledDispatchThrough()) settled.settledDispatchThrough else settled.settledResultThrough
                require(settledDispatch in 0..minOf(settled.dispatchIssued, settled.settledResultThrough)) {
                    "settled dispatch exceeds its frontier"
                }
                market.copy(
                    dispatchIssued = settled.dispatchIssued,
                    settledResultThrough = settled.settledResultThrough,
                    settledDispatchThrough = settledDispatch,
                )
            }
        return control.copy(markets = markets)
    }

    /** 조회한 연속 주문 중 실제 프레임 예산에 들어가는 앞부분을 고른다. */
    internal fun encodeApplyPrefix(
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
            if (enabled) encodeCompactDispatch(correlationId, inputs, fromIndex, end, frameLimit)?.let { return it }
        }
        val commonBytes = HEADER_BYTES + CodedOutputStream.computeInt64Size(SplitDeliveryCommand.CORRELATION_ID_FIELD_NUMBER, correlationId)
        val first = dispatch(inputs[fromIndex])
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
                requireNextDispatch(inputs[fromIndex], inputs[index - 1], next)
                val wire = dispatch(next)
                val nextSize = bodySize + CodedOutputStream.computeMessageSize(entriesField, wire)
                val frameSize = commonBytes + batchTagBytes + CodedOutputStream.computeUInt32SizeNoTag(nextSize) + nextSize
                if (frameSize > frameLimit) break
                batch.addEntries(wire)
                bodySize = nextSize
            }
            if (batch.entriesCount > 1) {
                builder.applyBatch = batch.build()
                val compress = compressBatch && batch.entriesCount >= SplitBatchCompression.MIN_ENTRIES
                return frame(COMMAND_KIND, builder.build(), compress = compress) to batch.entriesCount
            }
        }
        builder.apply = first
        return frame(COMMAND_KIND, builder.build()) to 1
    }

    private fun encodeCompactDispatch(
        correlationId: Long,
        inputs: List<FundsOrderDispatch>,
        fromIndex: Int,
        end: Int,
        frameLimit: Int,
    ): Pair<ByteArray, Int>? {
        val anchor = inputs[fromIndex]
        val market = anchor.order.orderType == OrderType.MARKET
        val limitRequirement =
            if (market) {
                if (compactMarketDispatchAmount(anchor, anchor) == null) return null
                null
            } else {
                compactLimitRequirement(anchor) ?: return null
            }
        val seed = encode(correlationId, SplitOrderDeliveryCommand.Apply(anchor))
        var length = HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES + seed.size
        var count = 1
        for (index in fromIndex + 1 until end) {
            val entry = inputs[index]
            val previous = inputs[index - 1]
            if (entry.dispatchSequence - 1 != previous.dispatchSequence ||
                entry.admissionSequence <= previous.admissionSequence ||
                entry.marketAdmissionSequence - 1 != previous.marketAdmissionSequence
            ) {
                return null
            }
            val amount =
                if (limitRequirement == null) {
                    compactMarketDispatchAmount(anchor, entry) ?: break
                } else {
                    if (!compactLimitDispatchMatches(anchor, entry, limitRequirement)) break
                    null
                }
            val commonBytes =
                CodedOutputStream.computeUInt64SizeNoTag(entry.admissionSequence) +
                    CodedOutputStream.computeStringSizeNoTag(text(entry.order.userId.value))
            val rowBytes =
                if (amount == null) {
                    commonBytes
                } else {
                    commonBytes + CodedOutputStream.computeUInt64SizeNoTag(entry.marketAdmissionSequence) +
                        CodedOutputStream.computeUInt64SizeNoTag(amount)
                }
            if (rowBytes > frameLimit - length) break
            length += rowBytes
            count++
        }
        if (count < MIN_COMPACT_DISPATCH_ENTRIES) return null
        val version = if (market) COMPACT_MARKET_DISPATCH_VERSION else COMPACT_LIMIT_DISPATCH_VERSION
        val bytes = ByteArray(length)
        val prefix =
            ByteBuffer
                .wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort((length - HEADER_BYTES).toShort())
                .putShort(COMMAND_KIND.toShort())
                .putShort(SCHEMA.toShort())
                .putShort(version.toShort())
                .put(count.toByte())
                .putShort(seed.size.toShort())
                .put(seed)
        val output = CodedOutputStream.newInstance(bytes, prefix.position(), length - prefix.position())
        for (index in fromIndex + 1 until fromIndex + count) {
            val entry = inputs[index]
            output.writeUInt64NoTag(entry.admissionSequence)
            if (market) output.writeUInt64NoTag(entry.marketAdmissionSequence)
            output.writeStringNoTag(entry.order.userId.value)
            if (market) output.writeUInt64NoTag(entry.reservation.reservedAmount.value)
        }
        output.checkNoSpaceLeft()
        return bytes to count
    }

    private fun compactLimitRequirement(anchor: FundsOrderDispatch): ReservationRequirement? {
        val reservation = anchor.reservation
        val market = anchor.context.market
        val asset = if (anchor.order.side == Side.BUY) market.quoteAssetId else market.baseAssetId
        val fee = reservation.initialFeeReserveAmount
        val requirement = ReservationRequirement(asset, Amount(reservation.reservedAmount.value - fee.value), fee)
        return requirement.takeIf { compactLimitDispatchMatches(anchor, anchor, it) }
    }

    private fun compactLimitDispatchMatches(
        anchor: FundsOrderDispatch,
        entry: FundsOrderDispatch,
        requirement: ReservationRequirement,
    ): Boolean {
        val order = entry.order
        return entry.formatVersion == 2 && !entry.isCancellation && entry.stream == anchor.stream && entry.context == anchor.context &&
            order.marketId == anchor.stream.marketId && order.marketId == anchor.context.market.marketId &&
            order.orderType == OrderType.LIMIT && order.timeInForce == TimeInForce.GTC && order.expiresAtEpochMillis == null &&
            order.side == anchor.order.side && order.price != null && order.price == anchor.order.price &&
            order.quantity != null && order.quantity == anchor.order.quantity && order.quoteBudget == null &&
            entry.marketAdmissionSequence in 1..entry.dispatchSequence && entry.marketAdmissionSequence <= entry.admissionSequence &&
            TradingIdentifiers.matchesOrder(order.orderId, anchor.stream.fundsLineage, entry.admissionSequence) &&
            entry.reservation.matchesInitial(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                order.price,
                order.quantity,
                requirement,
                entry.context.feePolicySnapshot,
            )
    }

    private fun compactMarketDispatchAmount(
        anchor: FundsOrderDispatch,
        entry: FundsOrderDispatch,
    ): Long? {
        val order = entry.order
        val market = anchor.context.market
        if (entry.formatVersion != 2 || entry.isCancellation || entry.stream != anchor.stream || entry.context != anchor.context ||
            market.marketOrderProtectionBps == null || order.marketId != market.marketId || order.marketId != anchor.stream.marketId ||
            order.orderType != OrderType.MARKET || order.timeInForce != TimeInForce.IOC || order.side != anchor.order.side ||
            order.price != null || entry.marketAdmissionSequence !in 1..entry.dispatchSequence ||
            entry.marketAdmissionSequence > entry.admissionSequence ||
            !TradingIdentifiers.matchesOrder(order.orderId, anchor.stream.fundsLineage, entry.admissionSequence)
        ) {
            return null
        }
        val asset: AssetId
        val amount: Amount
        if (order.side == Side.BUY) {
            if (order.quantity != null) return null
            amount = order.quoteBudget ?: return null
            asset = market.quoteAssetId
        } else {
            if (order.quoteBudget != null) return null
            val quantity = order.quantity ?: return null
            if (quantity.value % market.quantityStep != 0L) return null
            amount = Amount(quantity.value)
            asset = market.baseAssetId
        }
        if (amount.isZero()) return null
        val original =
            entry.reservation.matchesInitial(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                null,
                order.quantity,
                ReservationRequirement(asset, amount, Amount.ZERO),
                entry.context.feePolicySnapshot,
                OrderType.MARKET,
                order.quoteBudget,
            )
        return amount.value.takeIf { original }
    }

    /** 공통 시장·정책은 기존 Apply의 검사를 거치며, 모든 행을 읽기 전에는 적용 명령을 돌려주지 않는다. */
    private fun decodeCompactDispatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        version: Int,
    ): SplitOrderDeliveryEnvelope {
        require(length > HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES + HEADER_BYTES)
        validate(bytes, offset, length, COMMAND_KIND, version)
        val market = version == COMPACT_MARKET_DISPATCH_VERSION
        val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val count = prefix.get().toInt() and 255
        require(count in MIN_COMPACT_DISPATCH_ENTRIES..MAX_BATCH_ENTRIES)
        val seedLength = prefix.short.toInt() and 65_535
        require(seedLength in HEADER_BYTES + 1..prefix.remaining())
        validate(bytes, prefix.position(), seedLength, COMMAND_KIND)
        val seed = decode(bytes, prefix.position(), seedLength)
        val anchor = requireNotNull((seed.command as? SplitOrderDeliveryCommand.Apply)?.input) { "compact dispatch seed is not an Apply" }
        val eligible = if (market) compactMarketDispatchAmount(anchor, anchor) != null else compactLimitRequirement(anchor) != null
        require(eligible && anchor.dispatchSequence <= Long.MAX_VALUE - (count - 1))
        val rowsOffset = prefix.position() + seedLength
        val input = CodedInputStream.newInstance(bytes, rowsOffset, offset + length - rowsOffset)
        val isBuy = anchor.order.side == Side.BUY
        val entries = ArrayList<FundsOrderDispatch>(count)
        entries.add(anchor)
        var previousAdmission = anchor.admissionSequence
        var previousMarketAdmission = anchor.marketAdmissionSequence
        repeat(count - 1) { index ->
            val dispatchSequence = anchor.dispatchSequence + index + 1L
            val admissionSequence = readRowSequence(input)
            val marketSequence = if (market) readRowSequence(input) else previousMarketAdmission + 1
            require(
                admissionSequence > previousAdmission && marketSequence - 1 == previousMarketAdmission &&
                    marketSequence <= admissionSequence && marketSequence <= dispatchSequence,
            )
            val user = UserId(readRowText(input, bytes, rowsOffset, offset + length))
            val amount = if (market) Amount(readRowSequence(input)) else anchor.reservation.reservedAmount
            val quantity =
                when {
                    !market -> anchor.order.quantity
                    isBuy -> null
                    else -> Quantity(amount.value).also { anchor.context.market.requireQuantityUnits(it) }
                }
            val budget = amount.takeIf { market && isBuy }
            val id = TradingIdentifiers.order(anchor.stream.fundsLineage, admissionSequence)
            val reservationOrder =
                when (val order = anchor.reservation.order) {
                    is ReservedLimitOrder -> order
                    is ReservedMarketBuy -> ReservedMarketBuy(amount)
                    is ReservedMarketSell -> ReservedMarketSell(requireNotNull(quantity))
                }
            entries.add(
                anchor.copy(
                    dispatchSequence = dispatchSequence,
                    admissionSequence = admissionSequence,
                    marketAdmissionSequence = marketSequence,
                    order = anchor.order.copy(orderId = id, userId = user, quantity = quantity, quoteBudget = budget),
                    reservation =
                        anchor.reservation.copy(
                            orderId = id,
                            userId = user,
                            order = reservationOrder,
                            reservedAmount = amount,
                            remainingAmount = amount,
                        ),
                ),
            )
            previousAdmission = admissionSequence
            previousMarketAdmission = marketSequence
        }
        require(input.isAtEnd) { "trailing compact dispatch bytes" }
        return SplitOrderDeliveryEnvelope(seed.correlationId, SplitOrderDeliveryCommand.ApplyBatch(entries))
    }

    private fun requireDispatchBatch(inputs: List<FundsOrderDispatch>) {
        require(inputContractVersion == 2 && inputs.size in 2..MAX_BATCH_ENTRIES) { "invalid dispatch batch count or contract" }
        val first = inputs.first()
        for (index in 1 until inputs.size) requireNextDispatch(first, inputs[index - 1], inputs[index])
    }

    private fun requireNextDispatch(
        first: FundsOrderDispatch,
        previous: FundsOrderDispatch,
        next: FundsOrderDispatch,
    ) {
        require(next.stream == first.stream && next.context == first.context) { "dispatch batch stream or context differs" }
        require(next.dispatchSequence - 1 == previous.dispatchSequence) { "dispatch batch sequence is not continuous" }
    }

    internal fun dispatch(input: FundsOrderDispatch): SplitDispatch {
        require(input.formatVersion == inputContractVersion) { "split input contract differs" }
        require(input.dispatchSequence > 0 && input.admissionSequence > 0 && input.marketAdmissionSequence > 0)
        val builder =
            SplitDispatch
                .newBuilder()
                .setFormatVersion(input.formatVersion)
                .setStream(stream(input.stream))
                .setDispatchSequence(input.dispatchSequence)
                .setAdmissionSequence(input.admissionSequence)
                .setMarketAdmissionSequence(input.marketAdmissionSequence)
                .setOrder(order(input.order))
                .setReservation(reservation(input.reservation))
                .setContext(context(input.context))
        if (inputContractVersion == 1) {
            require(!input.isCancellation) { "cancellation requires wire contract 2" }
        } else {
            requireCancellation(input)
            builder.inputKind = if (input.isCancellation) SplitInputKind.SPLIT_CANCEL else SplitInputKind.SPLIT_NEW
            input.cancel?.let { cancel ->
                builder.cancellation =
                    SplitCancellation
                        .newBuilder()
                        .setCancelId(text(cancel.cancelId))
                        .setRequestToken(token(cancel.requestToken))
                        .setCancelSequence(cancel.cancelSequence)
                        .setTargetInputSequence(cancel.targetInputSequence)
                        .build()
            }
        }
        return builder.build()
    }

    internal fun dispatch(wire: SplitDispatch): FundsOrderDispatch {
        require(
            wire.hasFormatVersion() && wire.hasStream() && wire.hasDispatchSequence() && wire.hasAdmissionSequence() &&
                wire.hasMarketAdmissionSequence() && wire.hasOrder() && wire.hasReservation() && wire.hasContext(),
        ) { "missing split SplitDispatch field" }
        require(wire.formatVersion == inputContractVersion) { "split input contract differs" }
        require(wire.dispatchSequence > 0 && wire.admissionSequence > 0 && wire.marketAdmissionSequence > 0)
        if (inputContractVersion == 1) {
            require(wire.inputKindValue == 0 && !wire.hasCancellation()) { "new input fields require wire contract 2" }
        } else {
            require(wire.inputKind == SplitInputKind.SPLIT_NEW || wire.inputKind == SplitInputKind.SPLIT_CANCEL)
            require(wire.hasCancellation() == (wire.inputKind == SplitInputKind.SPLIT_CANCEL)) { "split input kind differs" }
        }
        val cancel =
            if (wire.hasCancellation()) {
                complete(wire.cancellation)
                wire.cancellation.let {
                    FundsCancelDispatch(
                        text(it.cancelId),
                        token(it.requestToken),
                        it.cancelSequence,
                        it.targetInputSequence,
                    )
                }
            } else {
                null
            }
        return FundsOrderDispatch(
            stream(wire.stream),
            wire.dispatchSequence,
            wire.admissionSequence,
            wire.marketAdmissionSequence,
            order(wire.order),
            reservation(wire.reservation),
            context(wire.context),
            cancel,
            inputContractVersion,
        ).also { if (inputContractVersion == 2) requireCancellation(it) }
    }

    private fun requireCancellation(input: FundsOrderDispatch) {
        require(input.marketAdmissionSequence <= input.dispatchSequence && input.marketAdmissionSequence <= input.admissionSequence)
        input.cancel?.let {
            require(it.cancelSequence > 0 && it.cancelId == TradingIdentifiers.cancel(input.stream.fundsLineage, it.cancelSequence)) {
                "split cancellation identity differs"
            }
            require(it.requestToken.userId == input.order.userId) { "split cancellation requester differs" }
            require(it.targetInputSequence >= input.marketAdmissionSequence && it.targetInputSequence < input.dispatchSequence) {
                "split cancellation must follow its target input"
            }
        }
    }

    private fun token(value: RequestToken): SplitRequestToken =
        SplitRequestToken
            .newBuilder()
            .setUserId(text(value.userId.value))
            .setChannel(value.channel)
            .setEpoch(value.epoch)
            .setSequence(value.sequence)
            .build()

    private fun token(wire: SplitRequestToken): RequestToken {
        complete(wire)
        return RequestToken(UserId(text(wire.userId)), wire.channel, wire.epoch, wire.sequence)
    }

    private fun receipt(value: CancelReceipt): SplitCancelReceipt {
        val builder =
            SplitCancelReceipt
                .newBuilder()
                .setCode(
                    if (value.code ==
                        CancelCode.ACCEPTED
                    ) {
                        SplitCancelCode.SPLIT_CANCEL_ACCEPTED
                    } else {
                        SplitCancelCode.SPLIT_CANCEL_REJECTED
                    },
                )
        value.cancelId?.let { builder.cancelId = text(it) }
        value.targetOrderId?.let { builder.targetOrderId = text(it.value) }
        value.inputSequence?.let { builder.inputSequence = it }
        value.reason?.let { builder.reason = text(it) }
        return builder.build()
    }

    private fun receipt(wire: SplitCancelReceipt): CancelReceipt {
        require(inputContractVersion == 2)
        complete(wire, setOf("cancel_id", "target_order_id", "input_sequence", "reason"))
        val code =
            when (wire.code) {
                SplitCancelCode.SPLIT_CANCEL_ACCEPTED -> CancelCode.ACCEPTED
                SplitCancelCode.SPLIT_CANCEL_REJECTED -> CancelCode.REJECTED
                else -> throw IllegalArgumentException("unknown cancellation receipt code")
            }
        return CancelReceipt(
            code,
            if (wire.hasCancelId()) text(wire.cancelId) else null,
            if (wire.hasTargetOrderId()) OrderId(text(wire.targetOrderId)) else null,
            if (wire.hasInputSequence()) wire.inputSequence else null,
            if (wire.hasReason()) text(wire.reason) else null,
        )
    }

    private fun stream(value: FundsDispatchStream): SplitDispatchStream =
        SplitDispatchStream
            .newBuilder()
            .setFundsLineage(lineage(value.fundsLineage))
            .setMatchingLineage(lineage(value.matchingLineage))
            .setMarketId(text(value.marketId.value))
            .setDirection(SplitDirection.SPLIT_FUNDS_TO_MATCHING)
            .setOwnershipEpoch(value.ownershipEpoch)
            .setConfigurationVersion(value.configurationVersion)
            .build()

    private fun stream(wire: SplitDispatchStream): FundsDispatchStream {
        require(
            wire.hasFundsLineage() && wire.hasMatchingLineage() && wire.hasMarketId() && wire.hasDirection() &&
                wire.hasOwnershipEpoch() && wire.hasConfigurationVersion(),
        ) { "missing split SplitDispatchStream field" }
        require(wire.direction == SplitDirection.SPLIT_FUNDS_TO_MATCHING)
        return FundsDispatchStream(
            lineage(wire.fundsLineage),
            lineage(wire.matchingLineage),
            MarketId(text(wire.marketId)),
            wire.ownershipEpoch,
            wire.configurationVersion,
        )
    }

    private fun order(value: OrderAdmissionInput): SplitOrderInput {
        if (value.timeInForce == TimeInForce.FOK) {
            require(inputContractVersion == 2 && value.orderType == OrderType.LIMIT) { "FOK requires split limit order contract 2" }
        }
        requireExpiry(value.orderType, value.timeInForce, value.expiresAtEpochMillis)
        val requestedQuantity = value.quantity
        require(requestedQuantity == null || requestedQuantity.value > 0)
        return SplitOrderInput
            .newBuilder()
            .setMarketId(text(value.marketId.value))
            .setOrderId(text(value.orderId.value))
            .setUserId(text(value.userId.value))
            .setSide(WireSide.valueOf(value.side.name))
            .setOrderType(WireOrderType.valueOf(value.orderType.name))
            .setTimeInForce(WireTimeInForce.valueOf(value.timeInForce.name))
            .apply {
                value.price?.let { price = it.value }
                value.quantity?.let { quantity = it.value }
                value.quoteBudget?.let { quoteBudget = it.value }
                value.expiresAtEpochMillis?.let { expiresAtEpochMillis = it }
            }.build()
    }

    private fun order(wire: SplitOrderInput): OrderAdmissionInput {
        require(
            wire.hasMarketId() && wire.hasOrderId() && wire.hasUserId() && wire.hasSide() && wire.hasOrderType() && wire.hasTimeInForce(),
        ) { "missing split SplitOrderInput field" }
        require(!wire.hasQuantity() || wire.quantity > 0)
        val orderType = OrderType.valueOf(wire.orderType.name)
        val timeInForce = TimeInForce.valueOf(wire.timeInForce.name)
        if (timeInForce == TimeInForce.FOK) {
            require(inputContractVersion == 2 && orderType == OrderType.LIMIT) { "FOK requires split limit order contract 2" }
        }
        val expiresAt = if (wire.hasExpiresAtEpochMillis()) wire.expiresAtEpochMillis else null
        requireExpiry(orderType, timeInForce, expiresAt)
        requireOrderInputFields(
            orderType,
            Side.valueOf(wire.side.name),
            wire.hasPrice(),
            wire.hasQuantity(),
            wire.hasQuoteBudget(),
        )
        return OrderAdmissionInput(
            MarketId(text(wire.marketId)),
            OrderId(text(wire.orderId)),
            UserId(text(wire.userId)),
            Side.valueOf(wire.side.name),
            orderType,
            timeInForce,
            if (wire.hasPrice()) Price(wire.price) else null,
            if (wire.hasQuantity()) Quantity(wire.quantity) else null,
            if (wire.hasQuoteBudget()) Amount(wire.quoteBudget) else null,
            expiresAtEpochMillis = expiresAt,
        )
    }

    private fun requireExpiry(
        orderType: OrderType,
        timeInForce: TimeInForce,
        expiresAt: Long?,
    ) {
        if (timeInForce == TimeInForce.GTD) {
            require(inputContractVersion == 2 && orderType == OrderType.LIMIT && expiresAt != null) {
                "GTD requires an expiry and split limit order contract 2"
            }
        } else {
            require(expiresAt == null) { "only GTD may carry an expiry" }
        }
    }

    private fun fee(value: TradingFeePolicySnapshot): SplitFeePolicy =
        SplitFeePolicy
            .newBuilder()
            .setProductType(WireProductType.valueOf(value.productType.name))
            .setFeeTier(WireFeeTier.valueOf(value.feeTier.name))
            .setScheduleVersion(value.scheduleVersion)
            .setMakerPpm(value.feeRates.makerFeeRate.partsPerMillion)
            .setTakerPpm(value.feeRates.takerFeeRate.partsPerMillion)
            .build()

    private fun fee(wire: SplitFeePolicy): TradingFeePolicySnapshot {
        complete(wire)
        return TradingFeePolicySnapshot(
            FeeProductType.valueOf(wire.productType.name),
            FeeTier.valueOf(wire.feeTier.name),
            wire.scheduleVersion,
            MakerTakerFeeRates(FeeRate(wire.makerPpm), FeeRate(wire.takerPpm)),
        )
    }

    internal fun context(value: TradingMarketContext): SplitMarketContext {
        require(value.ordinal >= 0)
        val market = value.market
        return SplitMarketContext
            .newBuilder()
            .setMarketId(text(market.marketId.value))
            .setBaseAssetId(text(market.baseAssetId.value))
            .setQuoteAssetId(text(market.quoteAssetId.value))
            .setBaseAssetScale(market.baseAssetScale)
            .setPriceTick(market.priceTick)
            .setQuantityStep(market.quantityStep)
            .setFeePolicy(fee(value.feePolicySnapshot))
            .setOrdinal(value.ordinal)
            .apply { market.marketOrderProtectionBps?.let { marketOrderProtectionBps = it } }
            .build()
    }

    internal fun context(wire: SplitMarketContext): TradingMarketContext {
        require(
            wire.hasMarketId() && wire.hasBaseAssetId() && wire.hasQuoteAssetId() && wire.hasBaseAssetScale() &&
                wire.hasPriceTick() && wire.hasQuantityStep() && wire.hasFeePolicy() && wire.hasOrdinal(),
        ) { "missing split SplitMarketContext field" }
        require(wire.ordinal >= 0)
        return TradingMarketContext(
            MarketDefinition(
                MarketId(text(wire.marketId)),
                AssetId(text(wire.baseAssetId)),
                AssetId(text(wire.quoteAssetId)),
                wire.baseAssetScale,
                wire.priceTick,
                wire.quantityStep,
                if (wire.hasMarketOrderProtectionBps()) wire.marketOrderProtectionBps else null,
            ),
            fee(wire.feePolicy),
            wire.ordinal,
        )
    }

    private fun reservation(value: OrderReservation): SplitReservation {
        val builder =
            SplitReservation
                .newBuilder()
                .setMarketId(text(value.marketId.value))
                .setOrderId(text(value.orderId.value))
                .setUserId(text(value.userId.value))
                .setSide(WireSide.valueOf(value.side.name))
                .setAssetId(text(value.assetId.value))
                .setReservedAmount(value.reservedAmount.value)
                .setRemainingAmount(value.remainingAmount.value)
                .setFeePolicy(fee(value.feePolicySnapshot))
                .setInitialFeeReserveAmount(value.initialFeeReserveAmount.value)
                .setRemainingFeeReserveAmount(value.remainingFeeReserveAmount.value)
                .setStatus(SplitReservationStatus.valueOf("SPLIT_${value.status.name}"))
                .setFeeRemainder(value.feeRemainder.numerator)
        value.limitPrice?.let { builder.limitPrice = it.value }
        value.initialQuantity?.let { builder.initialQuantity = it.value }
        value.remainingQuantity?.let { builder.remainingQuantity = it.value }
        if (value.orderType != OrderType.LIMIT) builder.orderType = WireOrderType.valueOf(value.orderType.name)
        value.quoteBudget?.let { builder.quoteBudget = it.value }
        value.releasedAmount?.let { builder.releasedAmount = it.value }
        return builder.build()
    }

    private fun reservation(wire: SplitReservation): OrderReservation {
        require(
            wire.hasMarketId() && wire.hasOrderId() && wire.hasUserId() && wire.hasSide() && wire.hasAssetId() &&
                wire.hasReservedAmount() && wire.hasRemainingAmount() && wire.hasFeePolicy() && wire.hasInitialFeeReserveAmount() &&
                wire.hasRemainingFeeReserveAmount() && wire.hasStatus() && wire.hasFeeRemainder(),
        ) { "missing split SplitReservation field" }
        return OrderReservation.restore(
            MarketId(text(wire.marketId)),
            OrderId(text(wire.orderId)),
            UserId(text(wire.userId)),
            Side.valueOf(wire.side.name),
            AssetId(text(wire.assetId)),
            if (wire.hasLimitPrice()) Price(wire.limitPrice) else null,
            if (wire.hasInitialQuantity()) Quantity(wire.initialQuantity) else null,
            if (wire.hasRemainingQuantity()) Quantity(wire.remainingQuantity) else null,
            Amount(wire.reservedAmount),
            Amount(wire.remainingAmount),
            fee(wire.feePolicy),
            Amount(wire.initialFeeReserveAmount),
            Amount(wire.remainingFeeReserveAmount),
            OrderReservationStatus.valueOf(wire.status.name.removePrefix("SPLIT_")),
            FeeRemainder(wire.feeRemainder),
            if (wire.hasReleasedAmount()) Amount(wire.releasedAmount) else null,
            if (wire.hasOrderType()) OrderType.valueOf(wire.orderType.name) else OrderType.LIMIT,
            if (wire.hasQuoteBudget()) Amount(wire.quoteBudget) else null,
        )
    }

    private fun ack(value: FundsMatchingAppliedAck): SplitAppliedAck {
        require(value.through >= 0)
        return SplitAppliedAck
            .newBuilder()
            .setStream(stream(value.stream))
            .setThrough(value.through)
            .setContext(context(value.context))
            .build()
    }

    private fun ack(wire: SplitAppliedAck): FundsMatchingAppliedAck {
        complete(wire)
        require(wire.through >= 0)
        return FundsMatchingAppliedAck(stream(wire.stream), wire.through, context(wire.context))
    }

    internal fun lineage(value: ClusterLineage): SplitLineage =
        SplitLineage
            .newBuilder()
            .setHigh(value.high)
            .setLow(value.low)
            .build()

    internal fun lineage(wire: SplitLineage): ClusterLineage {
        require(wire.hasHigh() && wire.hasLow()) { "missing split SplitLineage field" }
        return ClusterLineage(wire.high, wire.low)
    }

    internal fun role(value: TradingServiceRole): SplitRole =
        when (value) {
            TradingServiceRole.FUNDS -> SplitRole.SPLIT_FUNDS
            TradingServiceRole.MATCHING -> SplitRole.SPLIT_MATCHING
            else -> throw IllegalArgumentException("integrated role cannot enter split wire")
        }

    internal fun role(wire: SplitRole): TradingServiceRole =
        when (wire) {
            SplitRole.SPLIT_FUNDS -> TradingServiceRole.FUNDS
            SplitRole.SPLIT_MATCHING -> TradingServiceRole.MATCHING
            else -> throw IllegalArgumentException("unknown split role")
        }

    private fun allowedControl(command: BoundedTradingCommand) {
        require(command !is BoundedTradingCommand.Execution && command !is BoundedTradingCommand.Quarantine) {
            "integrated execution and quarantine cannot enter split wire"
        }
        when (command) {
            is BoundedTradingCommand.Admit -> {
                require(!command.allowLimitFok || inputContractVersion == 2) { "FOK requires split input contract 2" }
                require(command.intent.timeInForce != TimeInForce.GTD || inputContractVersion == 2) {
                    "GTD requires split input contract 2"
                }
            }

            is BoundedTradingCommand.Acknowledge -> {
                text(command.userId.value)
                require(command.channel >= 0 && command.epoch > 0 && command.through >= 0)
            }

            is BoundedTradingCommand.Rotate -> {
                text(command.userId.value)
                require(command.channel >= 0 && command.expectedEpoch >= 0)
            }

            else -> {
                Unit
            }
        }
    }

    private fun fingerprint(value: String): String = value.also { require(it.matches(SHA256)) { "invalid topology SHA-256" } }

    private fun text(value: String): String {
        require(value.isNotBlank() && '\u0000' !in value)
        return AdmissionMessageFormat.text(value)
    }

    private fun complete(
        message: Message,
        optional: Set<String> = emptySet(),
    ) {
        require(message.descriptorForType.fields.all { it.name in optional || message.hasField(it) }) {
            "missing split ${message.descriptorForType.name} field"
        }
    }

    private fun known(message: Message) {
        AdmissionMessageFormat.verifyKnownFields(message)
        for ((_, value) in message.allFields) {
            fun check(field: Any) {
                when (field) {
                    is Message -> known(field)
                    is EnumValueDescriptor -> require(field.index >= 0) { "unknown split enum" }
                    is String -> text(field)
                }
            }
            if (value is List<*>) value.forEach { check(checkNotNull(it)) } else check(value)
        }
    }

    private fun frame(
        kind: Int,
        message: Message,
        schema: Int = SCHEMA,
        version: Int = inputContractVersion,
        maxBytes: Int = MAX_MESSAGE_BYTES,
        compress: Boolean = false,
    ): ByteArray {
        val size = message.serializedSize
        require(size in 1..maxBytes - HEADER_BYTES) { "split message exceeds frame limit" }
        val frameLength = HEADER_BYTES + size
        val bytes = if (compress) SplitBatchCompression.rawBuffer(frameLength) else ByteArray(frameLength)
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(size.toShort())
            .putShort(kind.toShort())
            .putShort(schema.toShort())
            .putShort(version.toShort())
        val output = CodedOutputStream.newInstance(bytes, HEADER_BYTES, size)
        message.writeTo(output)
        output.checkNoSpaceLeft()
        if (!compress) return bytes

        val compressed =
            SplitBatchCompression.compress(bytes, HEADER_BYTES, size, Short.SIZE_BYTES) ?: return bytes.copyOf(frameLength)
        ByteBuffer
            .wrap(compressed)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0, (compressed.size - HEADER_BYTES).toShort())
            .putShort(VERSION_OFFSET, COMPRESSED_BATCH_VERSION.toShort())
            .putShort(HEADER_BYTES, size.toShort())
        return compressed
    }

    private fun readCommandBody(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitDeliveryCommand {
        scanContractFields(bytes, offset, length, SplitDeliveryCommand.getDescriptor())
        return SplitDeliveryCommand.parser().parseFrom(bytes, offset, length)
    }

    private fun readCompressedDispatchBatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): SplitDeliveryCommand {
        require(length > Short.SIZE_BYTES) { "compressed dispatch body is missing" }
        val plainLength =
            ByteBuffer
                .wrap(bytes, offset, Short.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .short
                .toInt() and 65535
        require(plainLength in length + 1..MAX_BODY_BYTES) { "invalid compressed dispatch body length" }
        val plain = SplitBatchCompression.rawBuffer(plainLength)
        SplitBatchCompression.decompress(bytes, offset + Short.SIZE_BYTES, length - Short.SIZE_BYTES, plain, 0, plainLength)
        val command = readCommandBody(plain, 0, plainLength)
        require(command.hasApplyBatch() && command.applyBatch.entriesCount in SplitBatchCompression.MIN_ENTRIES..MAX_BATCH_ENTRIES) {
            "invalid compressed dispatch batch"
        }
        return command
    }

    private fun validate(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        kind: Int,
        version: Int = inputContractVersion,
    ) {
        require(offset >= 0 && length in HEADER_BYTES + 1..MAX_MESSAGE_BYTES && offset <= bytes.size - length) {
            "invalid split frame bounds"
        }
        val header = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        require(
            (header.short.toInt() and 65535) == length - HEADER_BYTES && (header.short.toInt() and 65535) == kind &&
                (header.short.toInt() and 65535) == SCHEMA && (header.short.toInt() and 65535) == version,
        ) { "unsupported split header" }
    }

    /** v1의 기존 해석은 유지하고 v2는 문자열·enum·타입까지 한 번의 스캔에서 검증한다. */
    private fun scanContractFields(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        descriptor: Descriptor,
    ) {
        val input = CodedInputStream.newInstance(bytes, offset, length)

        fun visit(type: Descriptor) {
            val seen = BooleanArray(type.fields.size)
            val oneofs = BooleanArray(type.oneofs.size)
            var dispatchEntries = 0
            while (!input.isAtEnd) {
                val tag = input.readTag()
                require(tag != 0)
                val field = requireNotNull(type.findFieldByNumber(WireFormat.getTagFieldNumber(tag))) { "unknown split field" }
                val newer =
                    when (type.name) {
                        "SplitDeliveryCommand" -> field.name == "cancel" || field.name == "apply_batch"
                        "SplitDeliveryReply" -> field.name == "cancellation" || field.name == "settlement_progress"
                        "SplitDispatch" -> field.number >= 9
                        else -> false
                    }
                require(inputContractVersion == 2 || !newer) { "new fields require split wire contract 2" }
                if (type.name == "SplitDispatchBatch") {
                    require(++dispatchEntries <= MAX_BATCH_ENTRIES) { "dispatch batch exceeds entry limit" }
                }
                if (inputContractVersion == 2 && !field.isRepeated) {
                    require(!seen[field.index]) { "duplicate split field" }
                    seen[field.index] = true
                    field.containingOneof?.let {
                        require(!oneofs[it.index]) { "duplicate split oneof" }
                        oneofs[it.index] = true
                    }
                }
                val wireType = WireFormat.getTagWireType(tag)
                if (inputContractVersion == 2) {
                    require(wireType == field.liteType.wireType) { "wrong split field wire type" }
                }
                when {
                    field.javaType == JavaType.MESSAGE && wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                        val size = input.readRawVarint32()
                        require(size in 0..MAX_MESSAGE_BYTES)
                        val old = input.pushLimit(size)
                        visit(field.messageType)
                        require(input.bytesUntilLimit == 0)
                        input.popLimit(old)
                    }

                    inputContractVersion == 2 && field.javaType == JavaType.STRING -> {
                        text(input.readStringRequireUtf8())
                    }

                    inputContractVersion == 2 && field.javaType == JavaType.ENUM -> {
                        val value = input.readInt64()
                        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "split enum overflows" }
                        require(field.enumType.findValueByNumber(value.toInt()) != null) { "unknown split enum" }
                    }

                    inputContractVersion == 2 && (field.javaType == JavaType.INT || field.javaType == JavaType.BOOLEAN) -> {
                        require(wireType == WireFormat.WIRETYPE_VARINT)
                        val value = input.readInt64()
                        if (field.javaType == JavaType.BOOLEAN) {
                            require(value == 0L || value == 1L) { "invalid split boolean" }
                        } else {
                            require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "split int32 overflows" }
                        }
                    }

                    else -> {
                        require(input.skipField(tag))
                    }
                }
            }
        }
        visit(descriptor)
    }

    companion object {
        const val HEADER_BYTES = 8
        const val MAX_MESSAGE_BYTES = 32_768
        const val MAX_BODY_BYTES = MAX_MESSAGE_BYTES - HEADER_BYTES
        const val MAX_BATCH_ENTRIES = 64
        const val MAX_SHARED_ADMISSION_ENTRIES = 32
        const val COMPACT_GTC_ADMISSION_ENTRIES = 64
        const val MAX_SHARED_ADMISSION_BYTES = 1_344
        private const val SHARED_BATCH_PREFIX_BYTES = Byte.SIZE_BYTES + Short.SIZE_BYTES
        private const val SHARED_ROW_FIXED_BYTES = 3 * Long.SIZE_BYTES + Int.SIZE_BYTES
        private const val SHARED_ADMISSION_BATCH_VERSION = 0x5102
        private const val COMPRESSED_BATCH_VERSION = 0x4002
        private const val COMPACT_MARKET_DISPATCH_VERSION = 0x4102
        private const val COMPACT_LIMIT_DISPATCH_VERSION = 0x4202
        private const val MIN_COMPACT_DISPATCH_ENTRIES = 8
        private const val BATCHED_ACK_REQUEST_VERSION = 0x5202
        private const val SETTLEMENT_PROGRESS_REQUEST_VERSION = 0x5302
        private const val COMPACT_GTC_ADMISSION_REQUEST_VERSION = 0x5402

        // 시장가 묶음을 이전 지정가 전용 헤더에서 해석하지 않는다.
        private const val MARKET_ADMISSION_VERSION_FLAG = 0x0800
        private const val BATCHED_ACK_REPLY_VERSION = 0x7202
        private const val SETTLEMENT_PROGRESS_REPLY_VERSION = 0x7302
        private const val ADMISSION_BATCH_CODE = "ADMISSION_BATCH"
        private const val CAPACITY_RETRY_CODE = "RETRYABLE_CAPACITY"
        private const val VERSION_OFFSET = 6
        private const val COMMAND_KIND = 1
        private const val REPLY_KIND = 2
        private const val SCHEMA = 88
        private const val MAX_MARKETS = 128
        private val SHA256 = Regex("[0-9a-f]{64}")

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
            val dispatch = maximum(SplitDispatch.getDefaultInstance()) as SplitDispatch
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
