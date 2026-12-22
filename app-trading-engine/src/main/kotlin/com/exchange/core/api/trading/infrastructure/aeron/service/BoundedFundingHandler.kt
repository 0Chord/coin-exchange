package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.trading.infrastructure.aeron.cluster.ClusterMessageOrigin
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeCallbackKind
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodePhase
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedMarketProgress
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.ledger.opening.OpeningBalanceConflictException
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.TradingCapacityException
import com.exchange.core.trading.request.TradingFundingInputException
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.execution.ExecutionReceipt
import com.exchange.core.trading.request.execution.ExecutionReply
import com.exchange.core.trading.request.execution.TradingInvariantViolation
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.runtime.TradingExecutionObserver
import com.exchange.core.trading.runtime.TradingState
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import org.agrona.DirectBuffer
import java.io.IOException
import java.time.Instant

internal class BoundedFundingHandler(
    private val runtime: FundingServiceRuntime,
    private val state: TradingState,
    private val publication: FundingPublication,
    private val serviceId: Int,
    private val boundedManifest: TradingClusterManifest,
    private val trustedBoundedControl: Boolean,
) {
    private val boundedCodec = BoundedTradingCodec()
    private val boundedStateCodec = BoundedTradingStateCodec()

    fun handle(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
    ) {
        val internal = ClusterMessageOrigin.isServiceMessage(buffer, offset, length, serviceId)
        val decoded =
            try {
                runtime.measure(TradingNodePhase.DECODE) {
                    if (length !in 9..BoundedTradingCodec.MAX_MESSAGE_BYTES) throw AdmissionMessageException("invalid bounded frame length")
                    boundedCodec.decode(ByteArray(length).also { buffer.getBytes(offset, it) })
                }
            } catch (error: AdmissionMessageException) {
                if (internal) throw error
                runtime.rejectMessage("MALFORMED_OR_UNSUPPORTED")
                return
            }
        val command = decoded.command
        if (internal != (command is BoundedTradingCommand.Execution)) {
            if (internal) error("unexpected internal bounded command")
            runtime.rejectMessage("UNAUTHORIZED_INTERNAL_COMMAND")
            return
        }
        val position = runtime.cluster.logPosition()
        val id = decoded.correlationId
        if (command !is BoundedTradingCommand.Initialize && command !is BoundedTradingCommand.Progress &&
            state.lifecycle != TradingLifecycle.RUNNING
        ) {
            val code = if (state.lifecycle == TradingLifecycle.QUARANTINED) "QUARANTINED" else "NOT_READY"
            sendBoundedReply(session, BoundedTradingReply(id, code, position), null, null)
            return
        }
        val response =
            when (command) {
                is BoundedTradingCommand.Initialize -> {
                    BoundedTradingReply(id, initialize(command), position)
                }

                is BoundedTradingCommand.Admit -> {
                    admit(command, id, position, timestamp)
                }

                is BoundedTradingCommand.Acknowledge -> {
                    val result = state.acknowledgeReceipts(command.userId, command.channel, command.epoch, command.through)
                    BoundedTradingReply(id, result.status.name, position, epoch = result.epoch, retiredThrough = result.retiredThrough)
                }

                is BoundedTradingCommand.Rotate -> {
                    val result = state.rotateEpoch(command.userId, command.channel, command.expectedEpoch)
                    BoundedTradingReply(id, result.status.name, position, epoch = result.epoch)
                }

                is BoundedTradingCommand.Funding -> {
                    fund(command, id, position)
                }

                is BoundedTradingCommand.Quarantine -> {
                    BoundedTradingReply(id, quarantine(command, position), position)
                }

                BoundedTradingCommand.Progress -> {
                    progress(id, position)
                }

                is BoundedTradingCommand.Execution -> {
                    return execute(session, command, timestamp, position)
                }
            }
        sendBoundedReply(session, response, null, null)
    }

    private fun initialize(command: BoundedTradingCommand.Initialize): String {
        if (!trustedBoundedControl) return "CONTROL_DISABLED"
        val manifest =
            try {
                boundedStateCodec.decodeManifest(command.manifest)
            } catch (_: IllegalArgumentException) {
                return "INVALID_MANIFEST"
            } catch (_: IOException) {
                return "INVALID_MANIFEST"
            }
        if (manifest != boundedManifest) return "MANIFEST_CONFLICT"
        val initialized = state.initialize(manifest)
        runtime.tradingReady = state.lifecycle == TradingLifecycle.RUNNING
        return initialized.name
    }

    private fun admit(
        command: BoundedTradingCommand.Admit,
        id: Long,
        position: Long,
        timestamp: Long,
    ): BoundedTradingReply {
        runtime.callbackCapture?.apply {
            kind = TradingNodeCallbackKind.ADMISSION
            userId = command.token.userId.value
            requestId =
                "${command.token.channel}/${command.token.epoch}/${command.token.sequence}"
        }
        return when (
            val admitted =
                runtime.measure(
                    TradingNodePhase.ADMISSION_APPLY,
                ) { state.admit(command.token, command.intent, Instant.ofEpochMilli(timestamp)) }
        ) {
            is AdmissionReply.Refused -> {
                BoundedTradingReply(id, admitted.reason, position)
            }

            is AdmissionReply.Recorded -> {
                val receipt = admitted.receipt
                runtime.callbackCapture?.sequence = receipt.admissionSequence
                if (admitted.newlyRecorded && receipt.code == AdmissionCode.ACCEPTED) {
                    publication.submitBoundedExecution(
                        ExecuteAdmission(
                            boundedManifest.lineage,
                            command.intent.marketId,
                            checkNotNull(receipt.marketAdmissionSequence),
                            checkNotNull(receipt.admissionSequence),
                        ),
                    )
                }
                BoundedTradingReply(id, receipt.code.name, position, receipt)
            }
        }
    }

    private fun fund(
        command: BoundedTradingCommand.Funding,
        id: Long,
        position: Long,
    ): BoundedTradingReply {
        runtime.callbackCapture?.kind = TradingNodeCallbackKind.FUNDING
        if (!trustedBoundedControl) return BoundedTradingReply(id, "CONTROL_DISABLED", position)
        val input = command.command
        return try {
            val result =
                runtime.measure(TradingNodePhase.FUNDING_APPLY) {
                    state.prepareDevelopmentBalance(input.opening, input.ledgerTransactionId, input.occurredAt)
                }
            BoundedTradingReply(id, "PREPARED", position, funding = result)
        } catch (_: OpeningBalanceRequestConflictException) {
            BoundedTradingReply(id, "PREPARATION_CONTENT_CONFLICT", position)
        } catch (_: OpeningBalanceConflictException) {
            BoundedTradingReply(id, "ACCOUNT_ALREADY_USED", position)
        } catch (input: TradingFundingInputException) {
            BoundedTradingReply(id, input.reason.name, position)
        } catch (_: TradingCapacityException) {
            BoundedTradingReply(id, "RETRYABLE_CAPACITY", position)
        }
    }

    private fun quarantine(
        command: BoundedTradingCommand.Quarantine,
        position: Long,
    ): String {
        if (!trustedBoundedControl) return "CONTROL_DISABLED"
        if (command.incidentPosition !in 0L..position || command.reason.isBlank() || command.reason.length > 128) {
            return "INVALID_INCIDENT"
        }
        state.quarantine(command.incidentPosition, command.reason)
        runtime.tradingReady = false
        return "QUARANTINED"
    }

    private fun progress(
        id: Long,
        position: Long,
    ): BoundedTradingReply {
        val progress = state.progress()
        return BoundedTradingReply(
            id,
            "PROGRESS",
            position,
            markets =
                progress.markets.map {
                    BoundedMarketProgress(it.marketId.value, it.lastAssigned, it.executedThrough)
                },
            lifecycle = progress.lifecycle.name,
            lastAdmissionSequence = progress.lastAdmissionSequence,
        )
    }

    private fun execute(
        session: ClientSession?,
        command: BoundedTradingCommand.Execution,
        timestamp: Long,
        position: Long,
    ) {
        val executionSequence = command.command.admissionSequence
        runtime.callbackCapture?.apply {
            kind = TradingNodeCallbackKind.EXECUTION
            sequence = command.command.admissionSequence
        }
        val result =
            try {
                runtime.measure(
                    TradingNodePhase.EXECUTION_TOTAL,
                ) {
                    state.executePending(
                        command.command,
                        Instant.ofEpochMilli(timestamp),
                        runtime.callbackCapture ?: TradingExecutionObserver.NONE,
                    )
                }
            } catch (violation: TradingInvariantViolation) {
                if (state.isBlocked) throw violation
                state.quarantine(position, violation.reason.name)
                runtime.tradingReady = false
                runtime.callbackCapture?.failed = true
                runtime.observation =
                    FundingObservation(
                        position,
                        null,
                        null,
                        malformedMessages = runtime.malformedMessages,
                        replyStatus = "QUARANTINED",
                        blocked = true,
                        appliedRole = runtime.cluster.role().name,
                        executionSequence = executionSequence,
                    )
                return
            }
        val execution =
            when (result) {
                is ExecutionReply.Applied -> result.receipt
                ExecutionReply.AlreadyPassed -> null
            }
        sendBoundedReply(session, null, executionSequence, execution)
    }

    private fun sendBoundedReply(
        session: ClientSession?,
        response: BoundedTradingReply?,
        sequence: Long?,
        execution: ExecutionReceipt?,
    ) {
        val applied =
            FundingObservation(
                runtime.cluster.logPosition(),
                null,
                null,
                malformedMessages = runtime.malformedMessages,
                replyStatus = if (sequence != null) "EXECUTED" else "BOUNDED_APPLIED",
                appliedRole = runtime.cluster.role().name,
                executionSequence = sequence,
                compactExecution = execution,
            )
        runtime.observation = applied
        if (response != null && runtime.cluster.role() == Cluster.Role.LEADER) {
            val encoded =
                runtime.measure(TradingNodePhase.REPLY_ENCODE) {
                    boundedCodec.encode(response.copy(lineage = boundedManifest.lineage))
                }
            runtime.observation =
                runtime.measure(TradingNodePhase.REPLY_OFFER) { publication.sendReply(session, encoded, applied) }
        }
    }
}
