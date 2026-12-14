package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.codec.AdmissionSettlementProgress
import com.exchange.core.api.trading.infrastructure.codec.BoundedMarketProgress
import com.exchange.core.api.trading.infrastructure.codec.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.OrderQueryRecovery
import com.exchange.core.api.trading.infrastructure.codec.OrderQueryRecoveryOrder
import com.exchange.core.api.trading.infrastructure.codec.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.OrderQuerySourceProgress
import com.exchange.core.api.trading.infrastructure.codec.OrderQuerySourceReply
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.SplitResultDeliveryReply
import com.exchange.core.api.trading.infrastructure.history.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.MatchingRoleSnapshotCodec
import com.exchange.core.common.MarketId
import com.exchange.core.ledger.opening.OpeningBalanceConflictException
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeReply
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.TradingCapacityException
import com.exchange.core.trading.request.TradingFundingInputException
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.Publication
import io.aeron.cluster.codecs.CloseReason
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.logbuffer.Header
import org.agrona.DirectBuffer
import org.agrona.concurrent.AgentTerminationException
import org.agrona.concurrent.UnsafeBuffer
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 분리 실행의 확정 callback만 상태를 변경한다. 전송 작업에는 공개한 불변 매칭 결과만 공유한다. */
internal class SplitTradingClusterAdapter(
    val role: TradingServiceRole,
    private val targetConfiguration: SplitTradingConfiguration,
    private val onFatal: (Throwable) -> Unit = {},
    private val resultDeliveryEnabled: Boolean = false,
    private val onArchiveApplied: ((Long) -> Unit)? = null,
    private val fundsArchiveFacts: FundsArchiveFacts? = null,
    private val onMatchingArchiveResult: ((MatchingResultEnvelope) -> Unit)? = null,
    private val onDeliveryGeneration: (() -> Unit)? = null,
    private val fixtureKeepDirectFundsDispatch: Boolean = false,
    fixtureCompactGtcResultProof: Boolean = false,
) : ClusteredService,
    FundsDispatchSource,
    MatchingResultSource {
    private val configurationHistory = generateSequence(targetConfiguration) { it.previousConfiguration }.toList()

    @Volatile private var configuration = targetConfiguration.genesisConfiguration
    private val recoveryLedgerEnabled = resultDeliveryEnabled && targetConfiguration.recoveryLedgerConfigured
    private val directDispatchReads =
        role == TradingServiceRole.FUNDS && resultDeliveryEnabled && configuration.directResultReads &&
            (fundsArchiveFacts == null || fixtureKeepDirectFundsDispatch)
    private var funds: BoundedFundingState? =
        if (role == TradingServiceRole.FUNDS) configuration.funds(recoveryLedgerEnabled, fundsArchiveFacts, directDispatchReads) else null
    private val directResultReads =
        role == TradingServiceRole.MATCHING && resultDeliveryEnabled && configuration.directResultReads && onMatchingArchiveResult == null
    private var matching: ReservedMatchingState? =
        if (role == TradingServiceRole.MATCHING) ReservedMatchingState(configuration.matchingConfiguration, directResultReads) else null
    private val codec = SplitOrderDeliveryCodec(configuration.inputContractVersion)
    private val resultCodec =
        SplitResultDeliveryCodec(configuration.inputContractVersion, fixtureCompactGtcResultProof = fixtureCompactGtcResultProof)
    val fixtureCompactGtcResultProofEnabled: Boolean get() = resultCodec.fixtureCompactGtcResultProof
    val fixtureCompactGtcProofRows: Long get() = resultCodec.fixtureCompactGtcProofRows
    private val queryCodec = OrderQuerySourceCodec(configuration.inputContractVersion)
    private var queryContexts = queryContexts(configuration)
    private var queryStreams = queryStreams(configuration)
    private var settlementCalculator =
        configuration.settlementCalculator(reuseSettlementPostings = fundsArchiveFacts?.reusesSettlementPostings == true)
    private lateinit var cluster: Cluster
    private lateinit var serviceThread: Thread
    private var liveLeader = false
    private var snapshotInProgress = false
    private var generationCounter = 0L
    private val reads = ArrayDeque<DispatchReadQuery>()
    private val resultReads = ArrayDeque<ResultReadQuery>()

    @Volatile
    var started: Boolean = false
        private set

    @Volatile
    var tradingReady: Boolean = false
        private set

    val activeConfigurationVersion: Long? get() =
        configuration.topology.fundsManifest.configurationVersion
            .takeIf { tradingReady }
    val targetConfigurationReady: Boolean get() = tradingReady && configuration === targetConfiguration

    @Volatile
    var failure: Throwable? = null
        private set

    @Volatile
    var lifecycle: TradingLifecycle = TradingLifecycle.UNINITIALIZED
        private set

    @Volatile
    var appliedLogPosition: Long = 0
        private set

    @Volatile
    var malformedMessages: Long = 0
        private set

    @Volatile
    private var generation: Long? = null

    @Volatile
    private var expirationDeadline: Long? = null

    init {
        require(role == TradingServiceRole.FUNDS || role == TradingServiceRole.MATCHING) { "split service requires a split role" }
        require(fundsArchiveFacts == null || (role == TradingServiceRole.FUNDS && configuration.archiveQueryEnabled))
        require(!fixtureKeepDirectFundsDispatch || (fundsArchiveFacts != null && directDispatchReads))
        require(onMatchingArchiveResult == null || (role == TradingServiceRole.MATCHING && configuration.archiveQueryEnabled))
    }

    override fun onStart(
        cluster: Cluster,
        snapshotImage: Image?,
    ) {
        check(!this::cluster.isInitialized) { "종료한 분리 서비스를 다시 시작할 수 없습니다" }
        this.cluster = cluster
        serviceThread = Thread.currentThread()
        try {
            cluster.timeUnit()?.let(::requireMillisecondClock)
            appliedLogPosition = cluster.logPosition()
            if (snapshotImage != null) {
                snapshotInProgress = true
                try {
                    val source = AeronSnapshotInput(snapshotImage, cluster)
                    val input =
                        if (configurationHistory.size == 1) {
                            source
                        } else {
                            BufferedInputStream(source).also { buffered ->
                                val savedConfiguration = snapshotConfiguration(buffered)
                                if (savedConfiguration !== configuration) {
                                    useConfiguration(
                                        savedConfiguration,
                                        newFunds(savedConfiguration),
                                        newMatching(savedConfiguration),
                                    )
                                }
                            }
                        }
                    when (role) {
                        TradingServiceRole.FUNDS -> {
                            val state =
                                FundsRoleSnapshotCodec().read(
                                    input,
                                    configuration.dispatchConfiguration,
                                    appliedLogPosition,
                                    configuration.resultLimits,
                                )
                            checkNotNull(funds).restoreFundsRecoveryState(state, configuration.settlementCalculator())
                        }

                        TradingServiceRole.MATCHING -> {
                            val state = MatchingRoleSnapshotCodec().read(input, configuration.matchingConfiguration, appliedLogPosition)
                            checkNotNull(matching).restore(state)
                        }

                        TradingServiceRole.INTEGRATED -> {
                            error("split role required")
                        }
                    }
                } finally {
                    snapshotInProgress = false
                }
            }
            started = true
            refreshReadiness()
            onArchiveApplied?.invoke(appliedLogPosition)
            // onStart 뒤에는 snapshot tail 재생이 남을 수 있다. 실제 LEADER 전환 전에는 세대를 게시하지 않는다.
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun queryContexts(configuration: SplitTradingConfiguration) =
        when (role) {
            TradingServiceRole.FUNDS -> configuration.topology.fundsManifest.markets
            TradingServiceRole.MATCHING -> configuration.matchingConfiguration.markets
            TradingServiceRole.INTEGRATED -> error("split role required")
        }.associateBy { it.market.marketId.value }

    private fun queryStreams(configuration: SplitTradingConfiguration) =
        queryContexts(configuration).mapValues { (_, context) ->
            val stream = configuration.dispatchConfiguration.stream(context.market.marketId)
            MatchingResultStream(
                stream.matchingLineage,
                stream.fundsLineage,
                stream.marketId,
                stream.ownershipEpoch,
                stream.configurationVersion,
            )
        }

    private fun newFunds(configuration: SplitTradingConfiguration): BoundedFundingState? =
        if (role == TradingServiceRole.FUNDS) configuration.funds(recoveryLedgerEnabled, fundsArchiveFacts, directDispatchReads) else null

    private fun newMatching(configuration: SplitTradingConfiguration): ReservedMatchingState? =
        if (role == TradingServiceRole.MATCHING) ReservedMatchingState(configuration.matchingConfiguration, directResultReads) else null

    private fun snapshotConfiguration(input: BufferedInputStream): SplitTradingConfiguration {
        val maxConfigurationBytes = 256 * 1_024
        input.mark(maxConfigurationBytes + 20)
        val prefix = DataInputStream(input)
        prefix.readInt()
        prefix.readInt()
        prefix.readLong()
        val length = prefix.readInt()
        require(length in 1..maxConfigurationBytes) { "분리 스냅샷 구성 길이가 올바르지 않습니다" }
        val configured = ByteArray(length).also(prefix::readFully)
        input.reset()
        return configurationHistory.singleOrNull { candidate ->
            val expected =
                when (role) {
                    TradingServiceRole.FUNDS -> FundsRoleSnapshotCodec().configurationBytes(candidate.dispatchConfiguration)
                    TradingServiceRole.MATCHING -> MatchingRoleSnapshotCodec().configurationBytes(candidate.matchingConfiguration)
                    TradingServiceRole.INTEGRATED -> error("split role required")
                }
            configured.contentEquals(expected)
        } ?: error("분리 스냅샷과 일치하는 마켓 구성 이력이 없습니다")
    }

    private fun activateMarkets(command: SplitOrderDeliveryCommand.ActivateMarkets): String {
        val next = configurationHistory.singleOrNull { it.topologySha256 == command.nextTopologySha256 }
        checkNotNull(next) { "확정 마켓 활성화에 필요한 구성 이력이 없습니다" }
        val previous = checkNotNull(next.previousConfiguration) { "선행 마켓 구성이 없습니다" }
        check(previous.topologySha256 == command.previousTopologySha256) { "마켓 활성화의 선행 증명이 다릅니다" }
        if (next.topology.fundsManifest.configurationVersion <= configuration.topology.fundsManifest.configurationVersion) {
            return "ALREADY_ACTIVATED"
        }
        check(configuration === previous && tradingReady) { "마켓 활성화가 현재 실행 구성과 이어지지 않습니다" }
        val nextFunds = newFunds(next)
        val nextMatching = newMatching(next)
        if (nextFunds != null) {
            val saved = checkNotNull(funds).fundsRecoveryState().appendMarkets(next)
            val calculator = next.settlementCalculator(reuseSettlementPostings = fundsArchiveFacts?.reusesSettlementPostings == true)
            nextFunds.restoreFundsRecoveryState(saved, calculator)
        }
        if (nextMatching != null) nextMatching.restore(checkNotNull(matching).recoveryState().appendMarkets(next))
        invalidateGeneration("새 마켓 활성화로 전달 조회 세대가 변경됐습니다")
        useConfiguration(next, nextFunds, nextMatching)
        refreshReadiness()
        refreshGeneration()
        return "ACTIVATED"
    }

    private fun useConfiguration(
        next: SplitTradingConfiguration,
        nextFunds: BoundedFundingState?,
        nextMatching: ReservedMatchingState?,
    ) {
        funds = nextFunds
        matching = nextMatching
        queryContexts = queryContexts(next)
        queryStreams = queryStreams(next)
        settlementCalculator = next.settlementCalculator(reuseSettlementPostings = fundsArchiveFacts?.reusesSettlementPostings == true)
        configuration = next
    }

    override fun onSessionMessage(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        header: Header,
    ) {
        applyMessage(session, timestamp, buffer, offset, length)
        onArchiveApplied?.invoke(appliedLogPosition)
        if (directDispatchReads && generation != null) {
            val owner = checkNotNull(funds)
            if (tradingReady) owner.publishCommittedDispatch() else owner.invalidateCommittedDispatch()
        }
    }

    fun startArchiveReplay() {
        check(fundsArchiveFacts != null || onMatchingArchiveResult != null)
        check(!fixtureKeepDirectFundsDispatch && !started && failure == null && !this::cluster.isInitialized)
        serviceThread = Thread.currentThread()
        started = true
        refreshReadiness()
    }

    fun archiveRecoveryState(offset: Int): OrderQueryRecovery {
        check(started && !this::cluster.isInitialized)
        return checkNotNull(recoveryState(offset)) { "Archive 복구 계정 위치가 올바르지 않습니다" }
    }

    fun archiveRetiredThrough(marketId: MarketId): Long {
        check(started && !this::cluster.isInitialized)
        return if (role == TradingServiceRole.FUNDS) {
            val stream = configuration.dispatchConfiguration.stream(marketId)
            checkNotNull(funds).pendingDispatch(stream, 1, 1, 1).matchingAppliedThrough
        } else {
            val stream = configuration.matchingConfiguration.resultStream(marketId)
            checkNotNull(matching).readResults(stream, 1, 1, 1).fundsSettledThrough
        }
    }

    fun replayArchiveInput(frame: RecordedApplicationFrame) {
        check(!this::cluster.isInitialized && frame.position > appliedLogPosition)
        // 로그에 기록된 잘못된 업무 입력도 실제 서비스와 같은 거절을 재생한다.
        applyMessage(null, frame.timestamp, UnsafeBuffer(frame.bytes), 0, frame.bytes.size, frame.position)
    }

    private fun applyMessage(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        replayPosition: Long? = null,
    ) {
        ensureRunning()
        try {
            appliedLogPosition =
                if (replayPosition == null) {
                    requireMillisecondClock(cluster.timeUnit())
                    cluster.logPosition()
                } else {
                    replayPosition
                }
            if (offset >= 0 && length in 4..OrderQuerySourceCodec.MAX_CONTROL_BYTES && offset <= buffer.capacity() - length &&
                OrderQuerySourceCodec.isQueryFrame(buffer, offset, length)
            ) {
                onQueryMessage(session, ByteArray(length).also { buffer.getBytes(offset, it) })
                refreshReadiness()
                return
            }
            val bytes =
                try {
                    require(
                        offset >= 0 && length in 8..SplitResultDeliveryCodec.MAX_MESSAGE_BYTES && offset <= buffer.capacity() - length,
                    ) {
                        "invalid split frame range"
                    }
                    // 두 헤더의 schema 위치가 다르다. 기존 schema88의 길이 필드를 새 schema로 오인하지 않는다.
                    val orderFrame = (buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() and 65535) == 88
                    val resultFrame = (buffer.getShort(offset, ByteOrder.LITTLE_ENDIAN).toInt() and 65535) == 89
                    require(orderFrame || resultFrame) { "unknown split schema" }
                    require(
                        if (orderFrame) {
                            length <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES
                        } else {
                            length >=
                                SplitResultDeliveryCodec.HEADER_BYTES
                        },
                    )
                    ByteArray(length).also { buffer.getBytes(offset, it) }
                } catch (_: IllegalArgumentException) {
                    malformedMessages++
                    return
                }
            if ((buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() and 65535) != 88) {
                onResultMessage(session, timestamp, bytes)
                refreshReadiness()
                return
            }
            val envelope =
                try {
                    codec.decode(bytes)
                } catch (_: IllegalArgumentException) {
                    malformedMessages++
                    return
                }
            val command = envelope.command
            val reply =
                when (command) {
                    SplitOrderDeliveryCommand.DescribePeer -> {
                        val prepared =
                            targetConfiguration.topologySha256.takeIf {
                                tradingReady && targetConfiguration.previousConfiguration === configuration
                            }
                        response(envelope.correlationId, "DESCRIBED").copy(preparedActivationSha256 = prepared)
                    }

                    is SplitOrderDeliveryCommand.InitializeRole -> {
                        if (command.topologySha256 != configuration.topologySha256) {
                            response(envelope.correlationId, "TOPOLOGY_CONFLICT")
                        } else {
                            val initialized =
                                when (role) {
                                    TradingServiceRole.FUNDS -> checkNotNull(funds).initialize(configuration.topology.fundsManifest)
                                    TradingServiceRole.MATCHING -> checkNotNull(matching).initialize()
                                    TradingServiceRole.INTEGRATED -> error("split role required")
                                }
                            refreshReadiness()
                            refreshGeneration()
                            response(envelope.correlationId, initialized.name)
                        }
                    }

                    is SplitOrderDeliveryCommand.ActivateMarkets -> {
                        response(envelope.correlationId, activateMarkets(command))
                    }

                    is SplitOrderDeliveryCommand.Control -> {
                        if (role != TradingServiceRole.FUNDS) {
                            response(envelope.correlationId, "WRONG_ROLE")
                        } else {
                            val control = control(envelope.correlationId, command.command, timestamp)
                            response(envelope.correlationId, control.code).copy(control = control)
                        }
                    }

                    is SplitOrderDeliveryCommand.ControlBatch -> {
                        val first = command.commands.first().command as BoundedTradingCommand.Admit
                        val batchRefusal =
                            when {
                                first.intent.orderType == OrderType.MARKET && !configuration.compactMarketBatchesEnabled -> {
                                    "MARKET_BATCH_DISABLED"
                                }

                                first.allowLimitIoc && !configuration.compactResultBatchEnabled -> {
                                    "LIMIT_IOC_BATCH_DISABLED"
                                }

                                else -> {
                                    null
                                }
                            }
                        if (batchRefusal != null) {
                            if (session != null && liveLeader) {
                                for (entry in command.commands) {
                                    send(session, response(entry.correlationId, batchRefusal))
                                }
                            }
                            return
                        }
                        val canReply = session != null && liveLeader
                        val batched =
                            if (command.batchAcceptedReplies && canReply &&
                                cluster.role() == Cluster.Role.LEADER && role == TradingServiceRole.FUNDS
                            ) {
                                ArrayList<SplitOrderDeliveryReply>(command.commands.size)
                            } else {
                                null
                            }
                        val admittedAt = Instant.ofEpochMilli(timestamp)
                        for (entry in command.commands) {
                            val result =
                                if (role == TradingServiceRole.FUNDS) {
                                    admitOrder(entry.command as BoundedTradingCommand.Admit, admittedAt)
                                } else {
                                    null
                                }
                            val entryReply =
                                when {
                                    !canReply -> {
                                        null
                                    }

                                    result == null -> {
                                        response(entry.correlationId, "WRONG_ROLE")
                                    }

                                    else -> {
                                        val admitted = admissionReply(entry.correlationId, result)
                                        response(entry.correlationId, admitted.code).copy(control = admitted)
                                    }
                                }
                            refreshReadiness()
                            if (entryReply != null) {
                                if (batched == null) send(session, entryReply) else batched.add(entryReply)
                            }
                        }
                        if (batched != null) {
                            val recipient = checkNotNull(session)
                            val settlementProgress =
                                if (command.includeSettlementProgress && tradingReady && resultDeliveryEnabled) {
                                    val admission = command.commands.first().command as BoundedTradingCommand.Admit
                                    val stream = queryStreams[admission.intent.marketId.value]
                                    val ack = stream?.let { checkNotNull(funds).matchingSettlementAck(it) }
                                    ack?.let { AdmissionSettlementProgress(admission.intent.marketId, it.through) }
                                } else {
                                    null
                                }
                            var start = 0
                            while (start < batched.size) {
                                val end = minOf(start + SplitOrderDeliveryCodec.MAX_SHARED_ADMISSION_ENTRIES, batched.size)
                                val replies = batched.subList(start, end)
                                val bytes = codec.encodeAcceptedReplies(replies, settlementProgress)
                                if (bytes == null || !offerReply(recipient, bytes)) replies.forEach { send(recipient, it) }
                                start = end
                            }
                        }
                        return
                    }

                    is SplitOrderDeliveryCommand.Cancel -> {
                        when {
                            role != TradingServiceRole.FUNDS -> {
                                response(envelope.correlationId, "WRONG_ROLE")
                            }

                            !tradingReady -> {
                                response(envelope.correlationId, "NOT_READY")
                            }

                            !resultDeliveryEnabled -> {
                                response(envelope.correlationId, "UNSUPPORTED_COMMAND")
                            }

                            else -> {
                                when (val recorded = checkNotNull(funds).admitCancel(command.token, command.intent)) {
                                    is com.exchange.core.trading.request.CancelReply.Refused -> {
                                        response(envelope.correlationId, recorded.reason)
                                    }

                                    is com.exchange.core.trading.request.CancelReply.Recorded -> {
                                        response(envelope.correlationId, recorded.receipt.code.name).copy(cancellation = recorded.receipt)
                                    }
                                }
                            }
                        }
                    }

                    is SplitOrderDeliveryCommand.Apply -> {
                        when {
                            role != TradingServiceRole.MATCHING -> {
                                response(envelope.correlationId, "WRONG_ROLE")
                            }

                            !tradingReady -> {
                                response(envelope.correlationId, "NOT_READY")
                            }

                            else -> {
                                val applied = applyMatchingInput(command.input, timestamp)
                                publishMatchingResults()
                                // 전체 결과는 매칭 소유자에 남긴다. 원격으로는 적용 prefix와 GAP 위치만 보낸다.
                                response(
                                    envelope.correlationId,
                                    applied.status.name,
                                ).copy(ack = applied.ack, expectedSequence = applied.expectedSequence)
                            }
                        }
                    }

                    is SplitOrderDeliveryCommand.ApplyBatch -> {
                        applyOrderBatch(envelope.correlationId, command.inputs, timestamp).also { publishMatchingResults() }
                    }

                    is SplitOrderDeliveryCommand.RecordAck -> {
                        when {
                            role != TradingServiceRole.FUNDS -> {
                                response(envelope.correlationId, "WRONG_ROLE")
                            }

                            !tradingReady -> {
                                response(envelope.correlationId, "NOT_READY")
                            }

                            else -> {
                                val recorded = checkNotNull(funds).acknowledgeMatchingApplied(command.ack)
                                val ack =
                                    if (recorded.status.name == "ACKNOWLEDGED") {
                                        FundsMatchingAppliedAck(command.ack.stream, recorded.matchingAppliedThrough, command.ack.context)
                                    } else {
                                        null
                                    }
                                response(envelope.correlationId, recorded.status.name).copy(ack = ack)
                            }
                        }
                    }
                }
            refreshReadiness()
            send(session, reply)
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun applyMatchingInput(
        input: FundsOrderDispatch,
        timestamp: Long,
    ): MatchingIntakeReply {
        val applied = checkNotNull(matching).apply(input, timestamp)
        val archive = onMatchingArchiveResult
        if (archive != null) {
            applied.expirations.forEach(archive)
            if (applied.status == MatchingIntakeStatus.APPLIED) archive(checkNotNull(applied.result))
        }
        return applied
    }

    private fun applyOrderBatch(
        correlation: Long,
        inputs: List<FundsOrderDispatch>,
        timestamp: Long,
    ): SplitOrderDeliveryReply {
        if (role != TradingServiceRole.MATCHING) return response(correlation, "WRONG_ROLE")
        if (!tradingReady) return response(correlation, "NOT_READY")

        var ack: FundsMatchingAppliedAck? = null
        var status = MatchingIntakeStatus.APPLIED
        for (input in inputs) {
            val applied = applyMatchingInput(input, timestamp)
            status = applied.status
            when (status) {
                MatchingIntakeStatus.APPLIED, MatchingIntakeStatus.DUPLICATE, MatchingIntakeStatus.PRUNED -> {
                    ack = checkNotNull(applied.ack)
                }

                MatchingIntakeStatus.BUSY -> {
                    return response(correlation, status.name).copy(ack = ack, expectedSequence = input.dispatchSequence)
                }

                else -> {
                    return response(correlation, status.name).copy(expectedSequence = applied.expectedSequence)
                }
            }
        }
        return response(correlation, status.name).copy(ack = ack)
    }

    /** 결과 적용과 회수도 상대 호출의 수신이 아니라 자기 확정 로그 callback에서만 수행한다. */
    private fun onResultMessage(
        session: ClientSession?,
        timestamp: Long,
        bytes: ByteArray,
    ) {
        val envelope =
            try {
                resultCodec.decode(
                    bytes,
                    allowImmediateLimitCompact = configuration.compactResultBatchEnabled,
                    allowCompactGtc32 = configuration.compactGtcResult32Enabled,
                )
            } catch (_: IllegalArgumentException) {
                malformedMessages++
                return
            }
        val command = envelope.command
        val correlation = envelope.correlationId
        val reply =
            when {
                !resultDeliveryEnabled -> {
                    resultResponse(correlation, "UNSUPPORTED_MODE")
                }

                command == SplitResultDeliveryCommand.DescribePeer -> {
                    resultResponse(correlation, "DESCRIBED")
                }

                !tradingReady -> {
                    resultResponse(correlation, "NOT_READY")
                }

                else -> {
                    when (command) {
                        is SplitResultDeliveryCommand.Apply -> {
                            if (role != TradingServiceRole.FUNDS) {
                                resultResponse(correlation, "WRONG_ROLE")
                            } else {
                                val applied =
                                    checkNotNull(funds).applyMatchingResult(
                                        command.result,
                                        Instant.ofEpochMilli(timestamp),
                                        settlementCalculator,
                                        atLogPosition = appliedLogPosition,
                                    )
                                val code = if (applied.status == FundsResultStatus.RETRYABLE_CAPACITY) "NOT_READY" else applied.status.name
                                resultResponse(
                                    correlation,
                                    code,
                                ).copy(ack = applied.ack, expectedSequence = applied.expectedSequence)
                            }
                        }

                        is SplitResultDeliveryCommand.ApplyBatch -> {
                            if (role != TradingServiceRole.FUNDS) {
                                resultResponse(correlation, "WRONG_ROLE")
                            } else {
                                val applied =
                                    checkNotNull(funds).applyMatchingResultBatch(
                                        command.results,
                                        Instant.ofEpochMilli(timestamp),
                                        settlementCalculator,
                                        atLogPosition = appliedLogPosition,
                                    )
                                val code = if (applied.status == FundsResultStatus.RETRYABLE_CAPACITY) "NOT_READY" else applied.status.name
                                resultResponse(correlation, code).copy(ack = applied.ack, expectedSequence = applied.expectedSequence)
                            }
                        }

                        is SplitResultDeliveryCommand.Progress -> {
                            if (role != TradingServiceRole.FUNDS) {
                                resultResponse(correlation, "WRONG_ROLE")
                            } else {
                                val ack = checkNotNull(funds).matchingSettlementAck(command.stream)
                                if (ack == null || ack.context != command.context) {
                                    resultResponse(correlation, "INVALID_STREAM")
                                } else {
                                    resultResponse(correlation, "PROGRESS").copy(ack = ack)
                                }
                            }
                        }

                        SplitResultDeliveryCommand.ExpireDue -> {
                            if (role != TradingServiceRole.MATCHING) {
                                resultResponse(correlation, "WRONG_ROLE")
                            } else {
                                val owner = checkNotNull(matching)
                                for (marketId in queryContexts.keys.sorted()) {
                                    val expirations = owner.expireDue(MarketId(marketId), timestamp)
                                    if (onMatchingArchiveResult != null) expirations.forEach(onMatchingArchiveResult)
                                }
                                publishMatchingResults()
                                resultResponse(correlation, "APPLIED")
                            }
                        }

                        is SplitResultDeliveryCommand.RecordAck -> {
                            if (role != TradingServiceRole.MATCHING) {
                                resultResponse(correlation, "WRONG_ROLE")
                            } else {
                                val owner = checkNotNull(matching)
                                val recorded = owner.acknowledgeFundsSettled(command.ack)
                                if (recorded.status == MatchingResultAckStatus.ACKNOWLEDGED) {
                                    publishMatchingResults()
                                    // 확인된 prefix의 조회는 원본을 복사하지 않고 진행 정보만 읽는다.
                                    val progress = owner.readResults(command.ack.stream, 1, 1, 1)
                                    resultResponse(correlation, recorded.status.name).copy(
                                        ack =
                                            MatchingFundsSettledAck(
                                                command.ack.stream,
                                                recorded.fundsSettledThrough,
                                                command.ack.context,
                                            ),
                                        resultIssued = progress.resultIssued,
                                    )
                                } else {
                                    resultResponse(correlation, recorded.status.name)
                                }
                            }
                        }

                        SplitResultDeliveryCommand.DescribePeer -> {
                            error("describe was handled before readiness")
                        }
                    }
                }
            }
        sendResult(session, reply)
    }

    private fun queryReply(
        correlation: Long,
        code: String,
    ): OrderQuerySourceReply {
        val progress =
            if (!tradingReady || configuration.queryRetention == null) {
                emptyList()
            } else if (role == TradingServiceRole.FUNDS) {
                val owner = checkNotNull(funds)
                val admissions = checkNotNull(owner.queryAdmissionsProgress())
                listOf(OrderQuerySourceProgress(null, admissions.issued, admissions.retiredThrough)) +
                    queryStreams.map { (market, stream) ->
                        OrderQuerySourceProgress(
                            market = market,
                            issued = 0,
                            retiredThrough = 0,
                            financialThrough = owner.matchingSettlementAck(stream)?.through ?: 0,
                            settlement = owner.querySettlementsProgress(stream),
                        )
                    }
            } else {
                queryStreams.map { (market, stream) ->
                    val saved = checkNotNull(matching).queryResultsProgress(stream)!!
                    OrderQuerySourceProgress(market, saved.issued, saved.retiredThrough)
                }
            }
        return OrderQuerySourceReply(
            correlation,
            code,
            role,
            if (role == TradingServiceRole.FUNDS) configuration.fundsLineage else configuration.matchingLineage,
            configuration.topologySha256,
            configuration.queryRetention?.consumerId ?: "",
            queryStreams,
            queryContexts,
            progress,
            inputContractVersion = configuration.inputContractVersion,
            capabilityVersion = configuration.queryRetention?.capabilityVersion ?: 1,
            ledgerProgress = if (tradingReady) funds?.ledgerProgress() else null,
        )
    }

    private fun settlementQueryReply(
        correlation: Long,
        command: OrderQuerySourceCommand.Settlement,
    ): OrderQuerySourceReply {
        val source = checkNotNull(configuration.queryRetention)
        if (source.capabilityVersion < 2) return queryReply(correlation, "DISABLED")
        if (command.consumerId != source.consumerId) return queryReply(correlation, "INVALID_CONSUMER")
        val owner = funds ?: return queryReply(correlation, "INVALID_STREAM")
        val stream = queryStreams[command.market] ?: return queryReply(correlation, "INVALID_STREAM")
        return when (command) {
            is OrderQuerySourceCommand.ReadSettlements -> {
                val read = owner.readQuerySettlements(stream, command.fromSequence, 1, SettlementFact.MAX_CANONICAL_BYTES)
                val fact = read.entries.firstOrNull() ?: return queryReply(correlation, read.status.name)
                OrderQuerySourceReply(correlation, "FACT", settlement = fact)
            }

            is OrderQuerySourceCommand.AcknowledgeSettlements -> {
                val ack = owner.acknowledgeQuerySettlements(command.consumerId, stream, command.through)
                queryReply(correlation, ack.status.name)
            }
        }
    }

    private fun recoveryQueryReply(
        correlation: Long,
        command: OrderQuerySourceCommand.Recovery,
    ): OrderQuerySourceReply {
        if (!recoveryLedgerEnabled) return queryReply(correlation, "DISABLED")
        if (command.consumerId != checkNotNull(configuration.queryRetention).consumerId) {
            return queryReply(correlation, "INVALID_CONSUMER")
        }
        return when (command) {
            is OrderQuerySourceCommand.ReadLedger -> {
                val owner = funds ?: return queryReply(correlation, "INVALID_STREAM")
                val progress = checkNotNull(owner.ledgerProgress())
                when {
                    command.sequence <= progress.retiredThrough -> {
                        queryReply(correlation, "PRUNED")
                    }

                    command.sequence > progress.issued -> {
                        queryReply(correlation, "NOT_YET_ISSUED")
                    }

                    else -> {
                        val batch = owner.readLedgerBatch(command.sequence) ?: return queryReply(correlation, "RECOVERY_UNAVAILABLE")
                        OrderQuerySourceReply(correlation, "FACT", ledgerBatch = batch)
                    }
                }
            }

            is OrderQuerySourceCommand.AckLedger -> {
                val owner = funds ?: return queryReply(correlation, "INVALID_STREAM")
                val accepted = owner.acknowledgeLedger(command.through)
                queryReply(correlation, if (accepted) "ACKNOWLEDGED" else "INVALID_SEQUENCE")
            }

            is OrderQuerySourceCommand.DescribeRecovery -> {
                val recovery = recoveryState(command.offset) ?: return queryReply(correlation, "RECOVERY_CHANGED")
                queryReply(correlation, "RECOVERY").copy(recovery = recovery)
            }
        }
    }

    private fun recoveryState(offset: Int): OrderQueryRecovery? {
        val stream = queryStreams.values.single()
        val market = stream.marketId
        val pageSize = OrderQuerySourceCodec.RECOVERY_PAGE_ROWS
        val owner = funds
        if (owner != null) {
            val accounts = owner.recoveryAccounts(offset, pageSize) ?: return null
            val dispatchStream = configuration.dispatchConfiguration.stream(market)
            // 원본의 진행 위치만 읽으므로 주문 원문을 담을 공간은 요청하지 않는다.
            val dispatch = owner.pendingDispatch(dispatchStream, fromSequence = 1, maxEntries = 1, maxBytes = 1)
            val settled = checkNotNull(owner.matchingSettlementAck(stream))
            val orders =
                accounts.reservations.map { reservation ->
                    OrderQueryRecoveryOrder(
                        reservation.orderId,
                        reservation.userId,
                        reservation.remainingQuantity,
                        reservation.assetId,
                        reservation.remainingAmount,
                    )
                }
            return OrderQueryRecovery(
                logPosition = appliedLogPosition,
                issued = dispatch.issued,
                matchingAppliedThrough = dispatch.matchingAppliedThrough,
                resultThrough = settled.through,
                orders = orders,
                balances = accounts.balances,
                nextOffset = accounts.nextOffset,
            )
        }

        val book = checkNotNull(matching).recoveryOrders(market, offset, pageSize) ?: return null
        val orders = book.orders.map { order -> OrderQueryRecoveryOrder(order.orderId, order.userId, order.remainingQuantity) }
        return OrderQueryRecovery(
            logPosition = appliedLogPosition,
            issued = book.appliedThrough,
            matchingAppliedThrough = book.appliedThrough,
            resultThrough = book.resultIssued,
            orders = orders,
            nextOffset = book.nextOffset,
        )
    }

    private fun onQueryMessage(
        session: ClientSession?,
        bytes: ByteArray,
    ) {
        val envelope =
            try {
                queryCodec.decode(bytes)
            } catch (_: IllegalArgumentException) {
                malformedMessages++
                return
            }
        val command = envelope.command
        val correlation = envelope.correlationId
        val source = configuration.queryRetention
        if (command is OrderQuerySourceCommand.DescribeRecovery || command is OrderQuerySourceCommand.ReadLedger) {
            if (session == null || !liveLeader || cluster.role() != Cluster.Role.LEADER) return
        }
        val reply =
            when {
                source == null -> {
                    queryReply(correlation, "DISABLED")
                }

                !tradingReady -> {
                    queryReply(correlation, "NOT_READY")
                }

                command == OrderQuerySourceCommand.Describe -> {
                    queryReply(correlation, "DESCRIBED")
                }

                command is OrderQuerySourceCommand.Settlement -> {
                    settlementQueryReply(correlation, command)
                }

                command is OrderQuerySourceCommand.Recovery -> {
                    recoveryQueryReply(correlation, command)
                }

                else -> {
                    val consumer =
                        when (command) {
                            is OrderQuerySourceCommand.Read -> command.consumerId
                            is OrderQuerySourceCommand.Acknowledge -> command.consumerId
                        }
                    val market =
                        when (command) {
                            is OrderQuerySourceCommand.Read -> command.market
                            is OrderQuerySourceCommand.Acknowledge -> command.market
                        }
                    when {
                        consumer != source.consumerId -> {
                            queryReply(correlation, "INVALID_CONSUMER")
                        }

                        (market == null) != (role == TradingServiceRole.FUNDS) || (market != null && market !in queryStreams) -> {
                            queryReply(correlation, "INVALID_STREAM")
                        }

                        command is OrderQuerySourceCommand.Acknowledge -> {
                            val ack =
                                if (market == null) {
                                    checkNotNull(funds).acknowledgeQueryAdmissions(consumer, command.through)
                                } else {
                                    checkNotNull(
                                        matching,
                                    ).acknowledgeQueryResults(consumer, queryStreams.getValue(market), command.through)
                                }
                            queryReply(correlation, ack.status.name)
                        }

                        command is OrderQuerySourceCommand.Read && market == null -> {
                            val read =
                                checkNotNull(
                                    funds,
                                ).readQueryAdmissions(command.from, 1, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES.toLong())
                            read.entries.firstOrNull()?.let { OrderQuerySourceReply(correlation, "FACT", admission = it) }
                                ?: queryReply(correlation, read.status.name)
                        }

                        command is OrderQuerySourceCommand.Read -> {
                            val read =
                                checkNotNull(
                                    matching,
                                ).readQueryResults(
                                    queryStreams.getValue(checkNotNull(market)),
                                    command.from,
                                    1,
                                    SplitResultDeliveryCodec.MAX_MESSAGE_BYTES.toLong(),
                                )
                            read.entries.firstOrNull()?.let { OrderQuerySourceReply(correlation, "FACT", result = it) }
                                ?: queryReply(correlation, read.status.name)
                        }

                        else -> {
                            error("query command")
                        }
                    }
                }
            }
        if (session == null || !liveLeader || cluster.role() != Cluster.Role.LEADER) return
        val encoded =
            try {
                queryCodec.encodeReply(reply)
            } catch (failure: IllegalArgumentException) {
                if (reply.recovery == null) throw failure
                // 큰 상태도 서비스는 유지하고 대사 입력만 사용할 수 없음을 알린다.
                queryCodec.encodeReply(queryReply(correlation, "RECOVERY_TOO_LARGE"))
            }
        repeat(3) {
            if (!liveLeader || cluster.role() != Cluster.Role.LEADER) return
            val offered = session.offer(UnsafeBuffer(encoded), 0, encoded.size)
            if (offered > 0 || offered == Publication.CLOSED || offered == Publication.MAX_POSITION_EXCEEDED ||
                offered == Publication.NOT_CONNECTED
            ) {
                return
            }
            cluster.idleStrategy().idle()
        }
    }

    private fun resultResponse(
        correlationId: Long,
        code: String,
    ) = SplitResultDeliveryReply(
        correlationId,
        code,
        role,
        if (role == TradingServiceRole.FUNDS) configuration.fundsLineage else configuration.matchingLineage,
        configuration.resultTopologySha256,
        appliedLogPosition,
        lifecycle = lifecycle,
    )

    private fun sendResult(
        session: ClientSession?,
        reply: SplitResultDeliveryReply,
    ) {
        if (session == null || !liveLeader || cluster.role() != Cluster.Role.LEADER) return
        val bytes = resultCodec.encodeReply(reply)
        val buffer = UnsafeBuffer(bytes)
        repeat(3) {
            if (!liveLeader || cluster.role() != Cluster.Role.LEADER) return
            val offered = session.offer(buffer, 0, bytes.size)
            if (offered > 0 || offered == Publication.CLOSED || offered == Publication.MAX_POSITION_EXCEEDED ||
                offered == Publication.NOT_CONNECTED
            ) {
                return
            }
            cluster.idleStrategy().idle()
        }
    }

    private fun control(
        correlationId: Long,
        command: BoundedTradingCommand,
        timestamp: Long,
    ): BoundedTradingReply {
        val owner = checkNotNull(funds)

        fun reply(code: String) = BoundedTradingReply(correlationId, code, appliedLogPosition, lineage = configuration.fundsLineage)
        if (command is BoundedTradingCommand.Initialize || command is BoundedTradingCommand.Execution ||
            command is BoundedTradingCommand.Quarantine
        ) {
            return reply("UNSUPPORTED_COMMAND")
        }
        if (command != BoundedTradingCommand.Progress && !tradingReady) return reply("NOT_READY")
        return when (command) {
            is BoundedTradingCommand.Funding -> {
                try {
                    val prepared =
                        owner.prepareDevelopmentBalance(
                            command.command.opening,
                            command.command.occurredAt,
                            atLogPosition = appliedLogPosition,
                        )
                    reply("PREPARED").copy(funding = prepared)
                } catch (_: OpeningBalanceRequestConflictException) {
                    reply("PREPARATION_CONTENT_CONFLICT")
                } catch (_: OpeningBalanceConflictException) {
                    reply("ACCOUNT_ALREADY_USED")
                } catch (error: TradingFundingInputException) {
                    reply(error.reason.name)
                } catch (_: TradingCapacityException) {
                    reply("RETRYABLE_CAPACITY")
                }
            }

            is BoundedTradingCommand.Rotate -> {
                owner.rotateEpoch(command.userId, command.channel, command.expectedEpoch).let {
                    reply(it.status.name).copy(epoch = it.epoch)
                }
            }

            is BoundedTradingCommand.Acknowledge -> {
                owner.acknowledgeReceipts(command.userId, command.channel, command.epoch, command.through).let {
                    reply(it.status.name).copy(epoch = it.epoch, retiredThrough = it.retiredThrough)
                }
            }

            is BoundedTradingCommand.Admit -> {
                admissionReply(correlationId, admitOrder(command, Instant.ofEpochMilli(timestamp)))
            }

            BoundedTradingCommand.Progress -> {
                val progress = owner.progress()
                val hasSettlementProgress = tradingReady && resultDeliveryEnabled && configuration.inputContractVersion == 2
                val markets =
                    progress.markets.map { market ->
                        BoundedMarketProgress(
                            marketId = market.marketId.value,
                            lastAssigned = market.lastAssigned,
                            executedThrough = market.executedThrough,
                            dispatchIssued = if (hasSettlementProgress) market.dispatchIssued else null,
                            settledResultThrough = if (hasSettlementProgress) market.settledResultThrough else null,
                            settledDispatchThrough = if (hasSettlementProgress) market.settledDispatchThrough else null,
                        )
                    }
                reply("PROGRESS").copy(
                    lifecycle = progress.lifecycle.name,
                    lastAdmissionSequence = progress.lastAdmissionSequence,
                    markets = markets,
                )
            }

            else -> {
                reply("UNSUPPORTED_COMMAND")
            }
        }
    }

    private fun admitOrder(
        command: BoundedTradingCommand.Admit,
        admittedAt: Instant,
    ): AdmissionReply {
        if (!tradingReady) return AdmissionReply.Refused("NOT_READY")
        if (command.intent.timeInForce == TimeInForce.GTD && !resultDeliveryEnabled) return AdmissionReply.Refused("UNSUPPORTED_COMMAND")
        return checkNotNull(funds).admit(
            command.token,
            command.intent,
            admittedAt,
            atLogPosition = appliedLogPosition,
            allowLimitIoc = command.allowLimitIoc,
            allowLimitFok = command.allowLimitFok,
        )
    }

    private fun admissionReply(
        correlationId: Long,
        result: AdmissionReply,
    ): BoundedTradingReply =
        when (result) {
            is AdmissionReply.Refused -> {
                BoundedTradingReply(correlationId, result.reason, appliedLogPosition, lineage = configuration.fundsLineage)
            }

            is AdmissionReply.Recorded -> {
                BoundedTradingReply(
                    correlationId,
                    result.receipt.code.name,
                    appliedLogPosition,
                    lineage = configuration.fundsLineage,
                    admission = result.receipt,
                )
            }
        }

    private fun response(
        correlationId: Long,
        code: String,
    ) = SplitOrderDeliveryReply(
        correlationId,
        code,
        role,
        if (role == TradingServiceRole.FUNDS) configuration.fundsLineage else configuration.matchingLineage,
        configuration.topologySha256,
        appliedLogPosition,
        lifecycle = lifecycle.name,
    )

    private fun send(
        session: ClientSession?,
        reply: SplitOrderDeliveryReply,
    ) {
        // replay·팔로워의 mocked offer 양수를 송신 증거로 삼지 않는다.
        if (session == null || !liveLeader || cluster.role() != Cluster.Role.LEADER) return
        offerReply(session, codec.encodeReply(reply))
    }

    private fun offerReply(
        session: ClientSession,
        bytes: ByteArray,
    ): Boolean {
        val buffer = UnsafeBuffer(bytes)
        repeat(3) {
            if (!liveLeader || cluster.role() != Cluster.Role.LEADER) return false
            val offered = session.offer(buffer, 0, bytes.size)
            if (offered > 0) return true
            if (offered == Publication.CLOSED || offered == Publication.MAX_POSITION_EXCEEDED || offered == Publication.NOT_CONNECTED) {
                return false
            }
            cluster.idleStrategy().idle()
        }
        return false
    }

    override fun activeGeneration(): Long? = if (role == TradingServiceRole.FUNDS) generation else null

    override fun activeResultGeneration(): Long? = if (role == TradingServiceRole.MATCHING && resultDeliveryEnabled) generation else null

    override fun hasResultAt(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
    ): Boolean =
        directResultReads && activeResultGeneration() == generation &&
            checkNotNull(matching).hasCommittedResultAt(stream, fromSequence) && activeResultGeneration() == generation

    override fun expirationDeadline(generation: Long): Long? = if (activeResultGeneration() == generation) expirationDeadline else null

    private fun publishMatchingResults() {
        if (generation == null) return
        val owner = matching ?: return
        if (directResultReads) owner.publishCommittedResults()
        val deadline = owner.nextExpirationEpochMillis()
        if (expirationDeadline != deadline) {
            expirationDeadline = deadline
            onDeliveryGeneration?.invoke()
        }
    }

    override fun readDispatch(
        generation: Long,
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<FundsDispatchRead> {
        if (directDispatchReads && tradingReady && activeGeneration() == generation &&
            maxEntries <= configuration.deliveryLimits.maxReadEntries && maxBytes <= configuration.deliveryLimits.maxReadBytes
        ) {
            val page = checkNotNull(funds).readCommittedDispatch(stream, fromSequence, maxEntries, maxBytes)
            if (page != null && tradingReady && activeGeneration() == generation) return CompletableFuture.completedFuture(page)
        }
        val result = CompletableFuture<FundsDispatchRead>()
        synchronized(reads) {
            when {
                this.generation != generation || role != TradingServiceRole.FUNDS -> {
                    result.completeExceptionally(IllegalStateException("자금 리더 세대가 활성 상태가 아닙니다"))
                }

                maxEntries > configuration.deliveryLimits.maxReadEntries || maxBytes > configuration.deliveryLimits.maxReadBytes -> {
                    result.completeExceptionally(IllegalArgumentException("전달 조회가 고정된 batch 한도를 넘었습니다"))
                }

                reads.size >= MAX_READ_REQUESTS -> {
                    result.completeExceptionally(IllegalStateException("전달 조회 요청 버퍼가 가득 찼습니다"))
                }

                else -> {
                    reads.addLast(DispatchReadQuery(generation, stream, fromSequence, maxEntries, maxBytes, result))
                }
            }
        }
        return result
    }

    override fun readResults(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<MatchingResultRead> {
        if (directResultReads && activeResultGeneration() == generation &&
            maxEntries <= configuration.resultDeliveryLimits.maxReadEntries && maxBytes <= configuration.resultDeliveryLimits.maxReadBytes
        ) {
            val page = checkNotNull(matching).readCommittedResults(stream, fromSequence, maxEntries, maxBytes)
            if (page != null && activeResultGeneration() == generation) return CompletableFuture.completedFuture(page)
        }
        val result = CompletableFuture<MatchingResultRead>()
        synchronized(reads) {
            when {
                this.generation != generation || role != TradingServiceRole.MATCHING || !resultDeliveryEnabled -> {
                    result.completeExceptionally(IllegalStateException("매칭 리더 세대가 활성 상태가 아닙니다"))
                }

                maxEntries > configuration.resultDeliveryLimits.maxReadEntries ||
                    maxBytes > configuration.resultDeliveryLimits.maxReadBytes -> {
                    result.completeExceptionally(IllegalArgumentException("결과 조회가 고정 batch 한도를 넘었습니다"))
                }

                resultReads.size >= MAX_RESULT_READ_REQUESTS -> {
                    result.completeExceptionally(IllegalStateException("결과 조회 요청 버퍼가 가득 찼습니다"))
                }

                else -> {
                    resultReads.addLast(ResultReadQuery(generation, stream, fromSequence, maxEntries, maxBytes, result))
                }
            }
        }
        return result
    }

    override fun doBackgroundWork(nowNs: Long): Int {
        if (!started || snapshotInProgress || generation == null) return 0
        ensureRunning()
        if (role == TradingServiceRole.MATCHING) return readMatchingResults()
        var work = 0
        repeat(MAX_READ_REQUESTS) {
            val request = synchronized(reads) { if (reads.isEmpty()) null else reads.removeFirst() } ?: return work
            work++
            if (request.result.isDone) return@repeat
            if (request.generation != generation) {
                request.result.completeExceptionally(IllegalStateException("전달 조회의 리더 세대가 만료됐습니다"))
                return@repeat
            }
            try {
                request.result.complete(
                    checkNotNull(funds).pendingDispatch(request.stream, request.fromSequence, request.maxEntries, request.maxBytes),
                )
            } catch (error: Throwable) {
                request.result.completeExceptionally(error)
            }
        }
        return work
    }

    private fun readMatchingResults(): Int {
        var work = 0
        repeat(MAX_RESULT_READ_REQUESTS) {
            val request = synchronized(reads) { if (resultReads.isEmpty()) null else resultReads.removeFirst() } ?: return work
            work++
            if (request.result.isDone) return@repeat
            if (request.generation != generation) {
                request.result.completeExceptionally(IllegalStateException("결과 조회의 리더 세대가 만료됐습니다"))
                return@repeat
            }
            try {
                request.result.complete(
                    checkNotNull(matching).readResults(request.stream, request.fromSequence, request.maxEntries, request.maxBytes),
                )
            } catch (error: Throwable) {
                request.result.completeExceptionally(error)
            }
        }
        return work
    }

    override fun onTakeSnapshot(snapshotPublication: ExclusivePublication) {
        ensureRunning()
        try {
            check(tradingReady && lifecycle == TradingLifecycle.RUNNING) { "초기화 전 분리 역할은 Snapshot을 만들 수 없습니다" }
            snapshotInProgress = true
            invalidateGeneration("Snapshot 처리로 전달 조회 세대가 만료됐습니다")
            val output = AeronSnapshotOutput(snapshotPublication, cluster)
            when (role) {
                TradingServiceRole.FUNDS -> {
                    FundsRoleSnapshotCodec().write(
                        checkNotNull(funds).fundsRecoveryState(),
                        cluster.logPosition(),
                        output,
                    )
                }

                TradingServiceRole.MATCHING -> {
                    MatchingRoleSnapshotCodec().write(
                        checkNotNull(matching).recoveryState(),
                        cluster.logPosition(),
                        output,
                    )
                }

                TradingServiceRole.INTEGRATED -> {
                    error("split role required")
                }
            }
            output.flush()
        } catch (error: Throwable) {
            fail(error)
        } finally {
            snapshotInProgress = false
            refreshGeneration()
        }
    }

    override fun onRoleChange(newRole: Cluster.Role) {
        liveLeader = newRole == Cluster.Role.LEADER
        invalidateGeneration("역할 변경으로 전달 조회 세대가 만료됐습니다")
        refreshGeneration()
    }

    private fun refreshReadiness() {
        lifecycle = funds?.lifecycle ?: checkNotNull(matching).lifecycle
        tradingReady = started && failure == null && lifecycle == TradingLifecycle.RUNNING
    }

    private fun refreshGeneration() {
        val sends = role == TradingServiceRole.FUNDS || (resultDeliveryEnabled && role == TradingServiceRole.MATCHING)
        if (generation == null && sends && started && targetConfigurationReady && liveLeader && !snapshotInProgress &&
            failure == null
        ) {
            synchronized(reads) {
                generationCounter = Math.addExact(generationCounter, 1L)
                if (directDispatchReads) checkNotNull(funds).publishCommittedDispatch()
                if (directResultReads) checkNotNull(matching).publishCommittedResults()
                expirationDeadline = matching?.nextExpirationEpochMillis()
                generation = generationCounter
            }
            onDeliveryGeneration?.invoke()
        }
    }

    private fun invalidateGeneration(reason: String) {
        val waiting =
            synchronized(reads) {
                generation = null
                expirationDeadline = null
                if (directDispatchReads) checkNotNull(funds).invalidateCommittedDispatch()
                if (directResultReads) checkNotNull(matching).invalidateCommittedResults()
                (reads.map { it.result } + resultReads.map { it.result }).also {
                    reads.clear()
                    resultReads.clear()
                }
            }
        waiting.forEach { it.completeExceptionally(IllegalStateException(reason)) }
    }

    private fun ensureRunning() {
        failure?.let { throw AgentTerminationException("분리 역할 서비스가 중단됐습니다", it) }
        check(started && Thread.currentThread() === serviceThread) { "분리 상태는 실행 중인 서비스 스레드에서만 접근합니다" }
    }

    private fun requireMillisecondClock(unit: TimeUnit?) {
        check(unit == TimeUnit.MILLISECONDS) { "개발 거래 시각은 밀리초여야 합니다" }
    }

    private fun fail(error: Throwable): Nothing {
        failure = error
        started = false
        tradingReady = false
        liveLeader = false
        invalidateGeneration("분리 역할 서비스가 실패했습니다")
        try {
            onFatal(error)
        } catch (notificationFailure: Throwable) {
            if (notificationFailure !== error) error.addSuppressed(notificationFailure)
        }
        throw AgentTerminationException("분리 역할 서비스가 실패했습니다", error)
    }

    override fun onTerminate(cluster: Cluster) {
        started = false
        tradingReady = false
        liveLeader = false
        invalidateGeneration("분리 역할 서비스가 종료됐습니다")
    }

    override fun onSessionOpen(
        session: ClientSession,
        timestamp: Long,
    ) = Unit

    override fun onSessionClose(
        session: ClientSession,
        timestamp: Long,
        closeReason: CloseReason,
    ) = Unit

    override fun onTimerEvent(
        correlationId: Long,
        timestamp: Long,
    ) = Unit

    override fun onNewLeadershipTermEvent(
        leadershipTermId: Long,
        logPosition: Long,
        timestamp: Long,
        termBaseLogPosition: Long,
        leaderMemberId: Int,
        logSessionId: Int,
        timeUnit: TimeUnit,
        appVersion: Int,
    ) {
        try {
            requireMillisecondClock(timeUnit)
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private data class DispatchReadQuery(
        val generation: Long,
        val stream: FundsDispatchStream,
        val fromSequence: Long,
        val maxEntries: Int,
        val maxBytes: Long,
        val result: CompletableFuture<FundsDispatchRead>,
    )

    private data class ResultReadQuery(
        val generation: Long,
        val stream: MatchingResultStream,
        val fromSequence: Long,
        val maxEntries: Int,
        val maxBytes: Long,
        val result: CompletableFuture<MatchingResultRead>,
    )

    companion object {
        private const val MAX_RESULT_READ_REQUESTS = 4
        private const val MAX_READ_REQUESTS = 16
    }
}
