package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodePhase
import com.exchange.core.api.trading.infrastructure.codec.admission.ExecuteAdmissionCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.trading.request.execution.ExecuteAdmission
import io.aeron.Publication
import io.aeron.cluster.client.AeronCluster
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.logbuffer.BufferClaim
import org.agrona.concurrent.UnsafeBuffer

internal class FundingPublication(
    private val runtime: FundingServiceRuntime,
    private val maxReplyAttempts: Int,
    private val replyTimeoutNs: Long,
    private val maxExecutionOfferAttempts: Int,
    private val executionOfferTimeoutNs: Long,
) {
    private val executionCommands = ExecuteAdmissionCodec()
    private val executionClaim = BufferClaim()
    private val boundedCodec = BoundedTradingCodec()

    fun submitBoundedExecution(command: ExecuteAdmission) {
        val bytes = runtime.measure(TradingNodePhase.EXECUTION_ENCODE) { boundedCodec.encode(0, BoundedTradingCommand.Execution(command)) }
        val buffer = UnsafeBuffer(bytes)
        val deadline = System.nanoTime() + executionOfferTimeoutNs
        for (attempt in 1..maxExecutionOfferAttempts) {
            runtime.callbackCapture?.let { it.executionOfferAttempts++ }
            val result = runtime.measure(TradingNodePhase.EXECUTION_OFFER) { runtime.cluster.offer(buffer, 0, bytes.size) }
            runtime.callbackCapture?.executionOffer(result)
            if (result > 0) return
            check(
                result == Publication.BACK_PRESSURED || result == Publication.ADMIN_ACTION,
            ) { "bounded Execute submission failed: $result" }
            check(attempt < maxExecutionOfferAttempts && System.nanoTime() - deadline < 0) { "bounded Execute submission deadline" }
            runtime.measure(TradingNodePhase.EXECUTION_OFFER) { idleForRetry(attempt == 1) }
        }
    }

    /** 모든 사본이 같은 확정 승인에서 같은 순서로 생성한다. 업무 실행은 이 입력의 확정 뒤다. */
    fun submitExecution(sequence: Long) {
        val length = runtime.measure(TradingNodePhase.EXECUTION_ENCODE) { executionCommands.encodedLength(sequence) }
        val startNs = System.nanoTime()
        for (attempt in 1..maxExecutionOfferAttempts) {
            check(attempt == 1 || System.nanoTime() - startNs < executionOfferTimeoutNs) { "내부 실행 제출 기한을 초과했습니다: $sequence" }
            runtime.callbackCapture?.let { it.executionOfferAttempts++ }
            var acquired = false
            var committed = false
            val position =
                try {
                    val offered =
                        runtime.measure(TradingNodePhase.EXECUTION_OFFER) {
                            runtime.cluster.tryClaim(length, executionClaim).also { acquired = it > 0 }
                        }
                    runtime.callbackCapture?.executionOffer(offered)
                    if (offered > 0) {
                        runtime.measure(TradingNodePhase.EXECUTION_ENCODE) {
                            executionCommands.encodeInto(
                                sequence,
                                executionClaim.buffer(),
                                executionClaim.offset() + AeronCluster.SESSION_HEADER_LENGTH,
                            )
                        }
                        runtime.measure(TradingNodePhase.EXECUTION_OFFER) {
                            executionClaim.commit()
                            committed = true
                        }
                    }
                    offered
                } catch (failure: Throwable) {
                    if (acquired && !committed) {
                        try {
                            executionClaim.abort()
                        } catch (abortFailure: Throwable) {
                            if (abortFailure !== failure) failure.addSuppressed(abortFailure)
                        }
                    }
                    throw failure
                }
            if (position > 0) return
            check(position == Publication.BACK_PRESSURED || position == Publication.ADMIN_ACTION) {
                "내부 실행을 제출할 수 없습니다: sequence=$sequence, result=$position"
            }
            check(attempt < maxExecutionOfferAttempts && System.nanoTime() - startNs < executionOfferTimeoutNs) {
                "내부 실행 제출 재시도 한도를 초과했습니다: $sequence"
            }
            runtime.measure(TradingNodePhase.EXECUTION_OFFER) { idleForRetry(attempt == 1) }
        }
    }

    fun sendReply(
        session: ClientSession?,
        bytes: ByteArray,
        applied: FundingObservation,
    ): FundingObservation {
        if (session == null) return applied.copy(replyStatus = "NO_SESSION")
        val buffer = UnsafeBuffer(bytes)
        val startNs = System.nanoTime()
        for (attempt in 1..maxReplyAttempts) {
            if (attempt > 1 && System.nanoTime() - startNs >= replyTimeoutNs) {
                return applied.copy(replyAttempts = attempt - 1, replyStatus = "DEADLINE_EXCEEDED")
            }
            if (runtime.cluster.role() != Cluster.Role.LEADER) {
                return applied.copy(replyAttempts = attempt - 1, replyStatus = "NOT_LEADER")
            }
            if (session.isClosing) return applied.copy(replyAttempts = attempt - 1, replyStatus = "SESSION_CLOSING")
            runtime.callbackCapture?.let { it.replyAttempts++ }
            val position = session.offer(buffer, 0, bytes.size)
            runtime.callbackCapture?.replyOffer(position)
            if (position > 0) return applied.copy(replyAttempts = attempt, replyStatus = "OFFERED")
            val terminal =
                when (position) {
                    Publication.BACK_PRESSURED, Publication.ADMIN_ACTION -> null
                    Publication.NOT_CONNECTED -> "NOT_CONNECTED"
                    Publication.CLOSED -> "CLOSED"
                    Publication.MAX_POSITION_EXCEEDED -> "MAX_POSITION_EXCEEDED"
                    else -> "UNEXPECTED_PUBLICATION_RESULT: $position"
                }
            if (terminal != null) return applied.copy(replyAttempts = attempt, replyStatus = terminal)
            if (attempt == maxReplyAttempts) {
                return applied.copy(replyAttempts = attempt, replyStatus = "ATTEMPTS_EXHAUSTED")
            }
            if (System.nanoTime() - startNs >= replyTimeoutNs) {
                return applied.copy(replyAttempts = attempt, replyStatus = "DEADLINE_EXCEEDED")
            }
            idleForRetry(attempt == 1)
        }
        error("응답 재시도 경계에 도달할 수 없습니다")
    }

    private fun idleForRetry(firstRetry: Boolean) {
        val idle = runtime.cluster.idleStrategy()
        if (firstRetry) idle.reset()
        idle.idle()
    }
}
