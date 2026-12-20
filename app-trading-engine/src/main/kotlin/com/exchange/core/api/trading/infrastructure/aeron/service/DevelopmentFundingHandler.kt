package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.infrastructure.aeron.cluster.ClusterMessageOrigin
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeCallbackCapture
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeCallbackKind
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodePhase
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageReader
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.ExecuteAdmissionCodec
import com.exchange.core.ledger.opening.OpeningBalanceConflictException
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.runtime.TradingState
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import org.agrona.DirectBuffer
import java.time.Instant

internal class DevelopmentFundingHandler(
    private val runtime: FundingServiceRuntime,
    private val state: TradingState,
    private val publication: FundingPublication,
    private val markets: MarketRegistry,
    private val serviceId: Int,
) {
    private val commands = DevelopmentBalanceCommandCodec()
    private val results = DevelopmentBalanceResultCodec()
    private val admissionCommands = AdmissionCommandCodec()
    private val admissionResults = AdmissionResultCodec()
    private val executionCommands = ExecuteAdmissionCodec()

    fun handle(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
    ) {
        val capture = runtime.callbackCapture
        val internal = ClusterMessageOrigin.isServiceMessage(buffer, offset, length, serviceId)
        val command =
            try {
                runtime.measure(TradingNodePhase.DECODE) { decode(buffer, offset, length, internal) }
            } catch (error: AdmissionMessageException) {
                if (internal) throw error
                runtime.rejectMessage("MALFORMED_OR_UNSUPPORTED: ${error.message}")
                return
            }

        when (command) {
            is FundingInput.Funding -> handleFunding(session, command.value, capture)
            is FundingInput.Admission -> handleAdmission(session, command.value, capture)
            is FundingInput.Execution -> execute(command.value.admissionSequence, timestamp, capture)
        }
    }

    private fun handleFunding(
        session: ClientSession?,
        command: DevelopmentBalanceCommandPayload,
        capture: TradingNodeCallbackCapture?,
    ) {
        capture?.apply {
            kind = TradingNodeCallbackKind.FUNDING
            userId = command.opening.userId.value
            requestId = command.opening.preparationId
        }
        val prepared = runtime.measure(TradingNodePhase.FUNDING_APPLY) { prepare(command) }
        val reply =
            if (runtime.cluster.role() == Cluster.Role.LEADER) {
                runtime.measure(TradingNodePhase.REPLY_ENCODE) { results.encode(prepared) }
            } else {
                null
            }
        publish(session, reply, funding = prepared)
    }

    private fun handleAdmission(
        session: ClientSession?,
        command: AdmissionCommandPayload,
        capture: TradingNodeCallbackCapture?,
    ) {
        capture?.apply {
            kind = TradingNodeCallbackKind.ADMISSION
            userId = command.order.userId.value
            requestId = command.requestId
        }
        val admitted = admit(command)
        val reply =
            if (runtime.cluster.role() == Cluster.Role.LEADER) {
                runtime.measure(TradingNodePhase.REPLY_ENCODE) { admissionResults.encode(admitted) }
            } else {
                null
            }
        publish(session, reply, admission = admitted)
    }

    private fun publish(
        session: ClientSession?,
        reply: ByteArray?,
        funding: DevelopmentBalanceResultPayload? = null,
        admission: AdmissionResultPayload? = null,
    ) {
        val applied =
            FundingObservation(
                position = runtime.cluster.logPosition(),
                snapshot = null,
                result = funding,
                malformedMessages = runtime.malformedMessages,
                replyStatus =
                    when {
                        reply != null -> "PENDING"
                        session == null -> "NO_SESSION"
                        else -> "NOT_LEADER"
                    },
                admissionResult = admission,
                appliedRole = runtime.cluster.role().name,
            )
        runtime.observation = applied
        if (reply == null) return
        runtime.observation = runtime.measure(TradingNodePhase.REPLY_OFFER) { publication.sendReply(session, reply, applied) }
    }

    private fun execute(
        sequence: Long,
        timestamp: Long,
        capture: TradingNodeCallbackCapture?,
    ) {
        capture?.kind = TradingNodeCallbackKind.EXECUTION
        capture?.sequence = sequence
        val completion =
            runtime.measure(TradingNodePhase.EXECUTION_TOTAL) {
                val now = Instant.ofEpochMilli(timestamp)
                if (capture == null) state.executePending(sequence, now) else state.executePending(sequence, now, capture)
            }
        runtime.observation =
            FundingObservation(
                position = runtime.cluster.logPosition(),
                snapshot = null,
                result = null,
                malformedMessages = runtime.malformedMessages,
                replyStatus = "EXECUTED",
                appliedRole = runtime.cluster.role().name,
                executionSequence = sequence,
                executionCompletion = completion,
            )
    }

    private fun decode(
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        internal: Boolean,
    ): FundingInput {
        if (offset < 0 || length < AdmissionMessageFormat.HEADER_LENGTH ||
            length > AdmissionMessageFormat.MAX_MESSAGE_LENGTH || offset > buffer.capacity() - length
        ) {
            throw AdmissionMessageException("메시지 구간 또는 전체 길이가 잘못됐습니다")
        }
        val bytes = ByteArray(length)
        buffer.getBytes(offset, bytes)
        val kind = AdmissionMessageReader(bytes, 0, bytes.size).kind
        if (internal) {
            if (kind != AdmissionMessageFormat.EXECUTE_ADMISSION) throw AdmissionMessageException("내부 실행 명령 종류가 잘못됐습니다")
            return FundingInput.Execution(executionCommands.decode(bytes))
        }
        return when (kind) {
            AdmissionMessageFormat.DEVELOPMENT_BALANCE_COMMAND -> FundingInput.Funding(commands.decode(bytes))
            AdmissionMessageFormat.COMMAND -> FundingInput.Admission(admissionCommands.decode(bytes))
            else -> throw AdmissionMessageException("지원하지 않는 명령 종류입니다")
        }
    }

    private fun admit(command: AdmissionCommandPayload): AdmissionResultPayload {
        var knownRequest = false
        val capture = runtime.callbackCapture
        var phase = TradingNodePhase.ADMISSION_CONTEXT
        capture?.begin(phase)
        val result =
            try {
                val selected = markets[command.order.marketId]
                state.admitWithContextCheck(
                    command.requestId,
                    command.order,
                    selected?.market ?: command.market,
                    selected?.feePolicySnapshot ?: command.feePolicySnapshot,
                    command.ledgerTransactionId,
                    command.occurredAt,
                ) { known ->
                    knownRequest = known
                    val acceptedContext =
                        known ||
                            (
                                selected != null && command.market == selected.market &&
                                    command.feePolicySnapshot == selected.feePolicySnapshot
                            )
                    if (acceptedContext) {
                        capture?.end(phase)
                        phase = TradingNodePhase.ADMISSION_APPLY
                        capture?.begin(phase)
                    }
                    acceptedContext
                }
            } finally {
                capture?.end(phase)
            }
        if (result == null) {
            return AdmissionResultPayload.Rejected(
                command.order.userId.value,
                command.requestId,
                command.order.marketId.value,
                command.order.orderId.value,
                AdmissionResultPayload.Reason.EXECUTION_CONTEXT_MISMATCH,
            )
        }
        runtime.callbackCapture?.sequence = (result as? AdmissionDecision.Accepted)?.record?.sequence
        if (!knownRequest && result is AdmissionDecision.Accepted) publication.submitExecution(result.record.sequence)
        return AdmissionResultPayload.from(command, result)
    }

    private fun prepare(command: DevelopmentBalanceCommandPayload): DevelopmentBalanceResultPayload {
        val result =
            try {
                state.prepareDevelopmentBalance(command.opening, command.ledgerTransactionId, command.occurredAt)
            } catch (error: OpeningBalanceRequestConflictException) {
                return DevelopmentBalanceResultPayload.from(command, error)
            } catch (error: OpeningBalanceConflictException) {
                return DevelopmentBalanceResultPayload.from(command, error)
            }
        return DevelopmentBalanceResultPayload.from(command, result)
    }
}
