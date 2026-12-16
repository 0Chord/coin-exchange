package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.api.trading.infrastructure.recovery.gate.RecoveryDurabilityGate
import com.exchange.core.trading.request.topology.ClusterLineage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal class GatewayReplyHandler(
    private val session: GatewaySession,
    private val completions: GatewayCompletions,
    private val protectedLineage: ClusterLineage?,
    private val durabilityGate: RecoveryDurabilityGate?,
) {
    private val protectionWaiting = ConcurrentHashMap<Long, PendingGatewayCall<*>>()
    val listeners = BoundedGatewayReplies(::receiveControl, ::receiveCancellation)

    private fun receiveControl(response: BoundedTradingReply) {
        val pending = session.inFlight[response.correlationId] as? PendingGatewayCall.Control ?: return
        receiveReply(pending, response.lineage, response.appliedLogPosition, response)
    }

    private fun receiveCancellation(response: SplitOrderDeliveryReply) {
        val pending = session.inFlight[response.correlationId] as? PendingGatewayCall.Cancellation ?: return
        val receipt = response.cancellation
        if (receipt != null && receipt.targetOrderId != pending.command.intent.targetOrderId) return
        receiveReply(pending, response.lineage, response.appliedLogPosition, response)
    }

    private fun <T> receiveReply(
        pending: PendingGatewayCall<T>,
        lineage: ClusterLineage?,
        logPosition: Long,
        response: T,
    ) {
        val correlation = pending.correlation
        session.inFlight.remove(correlation)
        if (pending.isExpired() || session.shutdown?.hasEnded() == true) {
            completions.complete(pending, null, BoundedGatewayException("RESULT_UNCONFIRMED", true))
            return
        }
        if (durabilityGate == null) {
            completions.complete(pending, response, null)
            return
        }
        if (lineage != protectedLineage) {
            completions.complete(pending, null, BoundedGatewayException("PROTECTION_LINEAGE_MISMATCH", true))
            return
        }
        if (pending is PendingGatewayCall.Control && pending.command == BoundedTradingCommand.Progress) {
            completions.complete(pending, response, null)
            return
        }
        protectionWaiting[correlation] = pending
        try {
            durabilityGate
                .awaitProtected(checkNotNull(protectedLineage), logPosition)
                .thenApply { Unit }
                .toCompletableFuture()
                .orTimeout(maxOf(0L, pending.deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                .whenComplete { _, failure ->
                    protectionWaiting.remove(correlation, pending)
                    if (failure == null && !pending.isExpired() && session.shutdown?.hasEnded() != true) {
                        completions.complete(pending, response, null)
                    } else {
                        completions.complete(pending, null, BoundedGatewayException("REMOTE_PROTECTION_UNCONFIRMED", true))
                    }
                }
        } catch (_: Exception) {
            protectionWaiting.remove(correlation, pending)
            completions.complete(pending, null, BoundedGatewayException("REMOTE_PROTECTION_UNCONFIRMED", true))
        }
    }

    fun failOutstandingProtection() {
        protectionWaiting.values.forEach { completions.complete(it, null, BoundedGatewayException("REMOTE_PROTECTION_UNCONFIRMED", true)) }
        protectionWaiting.clear()
    }
}
