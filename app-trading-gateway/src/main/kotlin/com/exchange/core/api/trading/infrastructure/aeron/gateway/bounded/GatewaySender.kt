package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import io.aeron.Publication

internal class GatewaySender(
    private val session: GatewaySession,
    private val settings: AeronGatewaySettings,
    private val completions: GatewayCompletions,
    private val recoveryGate: HttpOrderRecoveryGate?,
    private val commandEncoder: (Long, BoundedTradingCommand) -> ByteArray,
    private val cancelEncoder: ((Long, SplitOrderDeliveryCommand.Cancel) -> ByteArray)?,
) {
    fun offerQueued(
        client: BoundedGatewayTransport,
        stopping: GatewayDrain?,
    ): Int {
        var work = 0
        while (!session.closing && session.inFlight.size < settings.maxInFlight) {
            val pending = session.queue.peek() ?: break
            if (!prepare(pending)) {
                work++
                continue
            }
            val bytes = checkNotNull(pending.bytes)
            if (session.closing || session.shutdown?.hasEnded() == true) break
            val offered = offer(pending, client, bytes)
            if (offered == null || offered < 0) session.observeFundsTerm(client)
            if (offered == Publication.NOT_CONNECTED && stopping != null) {
                session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
                break
            }
            if (offered == null) {
                if (session.closing || session.shutdown?.hasEnded() == true) break
                session.queue.poll()
                val refusalReason = if (pending.isExpired()) "QUEUE_TIMEOUT" else checkNotNull(recoveryGate).current.refusalReason
                completions.complete(pending, null, BoundedGatewayException(refusalReason, false))
                work++
                continue
            }
            if (offered > 0) {
                session.queue.poll()
                session.inFlight[pending.correlation] = pending
                work++
            } else {
                check(
                    offered == Publication.BACK_PRESSURED || offered == Publication.ADMIN_ACTION ||
                        offered == Publication.NOT_CONNECTED,
                ) { "bounded transport closed: $offered" }
                break
            }
        }
        return work
    }

    private fun prepare(pending: PendingGatewayCall<*>): Boolean {
        if (pending.bytes == null && !pending.isExpired()) {
            pending.correlation = session.nextCorrelationId()
            try {
                pending.bytes =
                    when (pending) {
                        is PendingGatewayCall.Control -> commandEncoder(pending.correlation, pending.command)
                        is PendingGatewayCall.Cancellation -> checkNotNull(cancelEncoder)(pending.correlation, pending.command)
                    }
            } catch (_: IllegalArgumentException) {
                check(session.queue.poll() === pending) { "gateway queue owner changed" }
                completions.complete(pending, null, BoundedGatewayException("INVALID_REQUEST", false))
                return false
            }
        }
        if (pending.isExpired()) {
            session.queue.poll()
            completions.complete(pending, null, BoundedGatewayException("QUEUE_TIMEOUT", false))
            return false
        }
        return true
    }

    private fun offer(
        pending: PendingGatewayCall<*>,
        client: BoundedGatewayTransport,
        bytes: ByteArray,
    ): Long? {
        val approval = pending.recoveryApproval ?: return client.offer(bytes)
        return checkNotNull(recoveryGate).tryOffer(approval, client) {
            if (session.closing || session.shutdown?.hasEnded() == true || pending.isExpired()) null else client.offer(bytes)
        }
    }
}
