package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.common.MarketId
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.service.ClientSession
import java.time.Instant

internal class SplitResultHandler(
    private val node: SplitTradingSession,
    private val replies: SplitClusterReplies,
    private val delivery: SplitDeliveryReads,
) {
    /** 결과 적용과 회수도 상대 호출의 수신이 아니라 자기 확정 로그 callback에서만 수행한다. */
    fun handle(
        session: ClientSession?,
        timestamp: Long,
        bytes: ByteArray,
    ) {
        val envelope =
            try {
                replies.resultCodec.decode(
                    bytes,
                    allowImmediateLimitCompact = node.configuration.compactResultBatchEnabled,
                    allowCompactGtc32 = node.configuration.compactGtcResult32Enabled,
                )
            } catch (_: IllegalArgumentException) {
                node.malformedMessages++
                return
            }
        val command = envelope.command
        val correlation = envelope.correlationId
        val reply =
            when {
                !node.resultDeliveryEnabled -> replies.resultResponse(correlation, "UNSUPPORTED_MODE")
                command == SplitResultDeliveryCommand.DescribePeer -> replies.resultResponse(correlation, "DESCRIBED")
                !node.tradingReady -> replies.resultResponse(correlation, "NOT_READY")
                else -> apply(command, correlation, timestamp)
            }
        replies.sendResult(session, reply)
    }

    private fun apply(
        command: SplitResultDeliveryCommand,
        correlation: Long,
        timestamp: Long,
    ): SplitResultDeliveryReply =
        when (command) {
            is SplitResultDeliveryCommand.Apply -> applyResult(correlation, command, timestamp)
            is SplitResultDeliveryCommand.ApplyBatch -> applyBatch(correlation, command, timestamp)
            is SplitResultDeliveryCommand.Progress -> progress(correlation, command)
            SplitResultDeliveryCommand.ExpireDue -> expire(correlation, timestamp)
            is SplitResultDeliveryCommand.RecordAck -> acknowledge(correlation, command)
            SplitResultDeliveryCommand.DescribePeer -> error("describe was handled before readiness")
        }

    private fun applyResult(
        correlation: Long,
        command: SplitResultDeliveryCommand.Apply,
        timestamp: Long,
    ): SplitResultDeliveryReply {
        if (node.role != TradingServiceRole.FUNDS) return replies.resultResponse(correlation, "WRONG_ROLE")
        val applied =
            checkNotNull(node.funds).applyMatchingResult(
                command.result,
                Instant.ofEpochMilli(timestamp),
                node.settlementCalculator,
                atLogPosition = node.appliedLogPosition,
            )
        val code = if (applied.status == FundsResultStatus.RETRYABLE_CAPACITY) "NOT_READY" else applied.status.name
        return replies
            .resultResponse(
                correlation,
                code,
            ).copy(ack = applied.ack, expectedSequence = applied.expectedSequence)
    }

    private fun applyBatch(
        correlation: Long,
        command: SplitResultDeliveryCommand.ApplyBatch,
        timestamp: Long,
    ): SplitResultDeliveryReply {
        if (node.role != TradingServiceRole.FUNDS) return replies.resultResponse(correlation, "WRONG_ROLE")
        val applied =
            checkNotNull(node.funds).applyMatchingResultBatch(
                command.results,
                Instant.ofEpochMilli(timestamp),
                node.settlementCalculator,
                atLogPosition = node.appliedLogPosition,
            )
        val code = if (applied.status == FundsResultStatus.RETRYABLE_CAPACITY) "NOT_READY" else applied.status.name
        return replies.resultResponse(correlation, code).copy(ack = applied.ack, expectedSequence = applied.expectedSequence)
    }

    private fun progress(
        correlation: Long,
        command: SplitResultDeliveryCommand.Progress,
    ): SplitResultDeliveryReply {
        if (node.role != TradingServiceRole.FUNDS) return replies.resultResponse(correlation, "WRONG_ROLE")
        val ack = checkNotNull(node.funds).matchingSettlementAck(command.stream)
        return if (ack == null || ack.context != command.context) {
            replies.resultResponse(correlation, "INVALID_STREAM")
        } else {
            replies.resultResponse(correlation, "PROGRESS").copy(ack = ack)
        }
    }

    private fun expire(
        correlation: Long,
        timestamp: Long,
    ): SplitResultDeliveryReply {
        if (node.role != TradingServiceRole.MATCHING) return replies.resultResponse(correlation, "WRONG_ROLE")
        val owner = checkNotNull(node.matching)
        for (marketId in node.queryContexts.keys.sorted()) {
            val expirations = owner.expireDue(MarketId(marketId), timestamp)
            if (node.onMatchingArchiveResult != null) expirations.forEach(node.onMatchingArchiveResult)
        }
        delivery.publishMatchingResults()
        return replies.resultResponse(correlation, "APPLIED")
    }

    private fun acknowledge(
        correlation: Long,
        command: SplitResultDeliveryCommand.RecordAck,
    ): SplitResultDeliveryReply {
        if (node.role != TradingServiceRole.MATCHING) return replies.resultResponse(correlation, "WRONG_ROLE")
        val owner = checkNotNull(node.matching)
        val recorded = owner.acknowledgeFundsSettled(command.ack)
        return if (recorded.status == MatchingResultAckStatus.ACKNOWLEDGED) {
            delivery.publishMatchingResults()
            val progress = owner.readResults(command.ack.stream, 1, 1, 1)
            replies.resultResponse(correlation, recorded.status.name).copy(
                ack =
                    MatchingFundsSettledAck(
                        command.ack.stream,
                        recorded.fundsSettledThrough,
                        command.ack.context,
                    ),
                resultIssued = progress.resultIssued,
            )
        } else {
            replies.resultResponse(correlation, recorded.status.name)
        }
    }
}
