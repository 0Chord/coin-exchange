package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.AdmissionSettlementProgress
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.order.OrderType
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import java.time.Instant

internal class SplitAdmissionBatch(
    private val node: SplitTradingSession,
    private val replies: SplitClusterReplies,
    private val control: SplitFundingControl,
) {
    fun admit(
        command: SplitOrderDeliveryCommand.ControlBatch,
        timestamp: Long,
        session: ClientSession?,
    ) {
        val first = command.commands.first().command as BoundedTradingCommand.Admit
        val refusal = refusal(first)
        if (refusal != null) {
            if (session != null && node.liveLeader) {
                for (entry in command.commands) replies.send(session, replies.response(entry.correlationId, refusal))
            }
            return
        }

        val canReply = session != null && node.liveLeader
        val batched =
            if (command.batchAcceptedReplies && canReply && node.cluster.role() == Cluster.Role.LEADER &&
                node.role == TradingServiceRole.FUNDS
            ) {
                ArrayList<SplitOrderDeliveryReply>(command.commands.size)
            } else {
                null
            }
        val admittedAt = Instant.ofEpochMilli(timestamp)
        for (entry in command.commands) {
            val result =
                if (node.role ==
                    TradingServiceRole.FUNDS
                ) {
                    control.admitOrder(entry.command as BoundedTradingCommand.Admit, admittedAt)
                } else {
                    null
                }
            val reply = if (canReply) responseFor(entry.correlationId, result) else null
            node.refreshReadiness()
            if (reply != null) {
                if (batched == null) replies.send(session, reply) else batched.add(reply)
            }
        }
        if (batched != null) {
            val progress = if (command.includeSettlementProgress) settlementProgress(first) else null
            sendBatch(checkNotNull(session), batched, progress, command.acceptsPolicyReplies)
        }
    }

    private fun refusal(first: BoundedTradingCommand.Admit): String? =
        when {
            first.intent.orderType == OrderType.MARKET && !node.configuration.compactMarketBatchesEnabled -> "MARKET_BATCH_DISABLED"
            first.allowLimitIoc && !node.configuration.compactResultBatchEnabled -> "LIMIT_IOC_BATCH_DISABLED"
            else -> null
        }

    private fun responseFor(
        correlationId: Long,
        result: AdmissionReply?,
    ): SplitOrderDeliveryReply {
        if (result == null) return replies.response(correlationId, "WRONG_ROLE")
        val admitted = control.admissionReply(correlationId, result)
        return replies.response(correlationId, admitted.code).copy(control = admitted)
    }

    private fun settlementProgress(admission: BoundedTradingCommand.Admit): AdmissionSettlementProgress? {
        if (!node.tradingReady || !node.resultDeliveryEnabled) return null
        val stream = node.queryStreams[admission.intent.marketId.value] ?: return null
        val ack = checkNotNull(node.funds).matchingSettlementAck(stream) ?: return null
        return AdmissionSettlementProgress(admission.intent.marketId, ack.through)
    }

    private fun sendBatch(
        recipient: ClientSession,
        batched: List<SplitOrderDeliveryReply>,
        settlementProgress: AdmissionSettlementProgress?,
        acceptsPolicyReplies: Boolean,
    ) {
        var start = 0
        while (start < batched.size) {
            val end = minOf(start + SplitOrderDeliveryCodec.MAX_SHARED_ADMISSION_ENTRIES, batched.size)
            val page = batched.subList(start, end)
            val bytes = replies.codec.encodeAcceptedReplies(page, settlementProgress, acceptsPolicyReplies)
            if (bytes == null || !replies.offerReply(recipient, bytes)) page.forEach { replies.send(recipient, it) }
            start = end
        }
    }
}
