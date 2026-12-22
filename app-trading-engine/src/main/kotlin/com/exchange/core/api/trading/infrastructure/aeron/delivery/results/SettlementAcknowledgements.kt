package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck

internal class SettlementAcknowledgements(
    private val limits: MatchingResultDeliveryLimits,
    private val streams: List<SettlementStream>,
    private val transport: MatchingResultDeliveryTransport,
    private val transmission: ResultTransmission,
    private val nanoTime: () -> Long,
) {
    var pending: PendingSettlementAck? = null
        private set
    val flushed: Boolean get() = pending == null && streams.all { it.pendingAck == null }

    fun acceptOrRefresh(
        stream: SettlementStream,
        ack: MatchingFundsSettledAck,
    ) {
        if (ack.through > stream.issued) {
            val previous = stream.pendingAck
            if (previous == null) stream.ackSince = nanoTime()
            if (previous == null || ack.through > previous.through) {
                stream.pendingAck = ack
                stream.needsIssuedRefresh = true
            }
            return
        }
        transmission.releaseThrough(stream, ack.through)
        if (ack.through > stream.confirmed) {
            val previous = stream.pendingAck
            if (previous == null) stream.ackSince = nanoTime()
            if (previous == null || ack.through >= previous.through) {
                stream.pendingAck = ack
                stream.needsIssuedRefresh = false
            }
            stream.ackCount = minOf(limits.ackBatchSize.toLong(), ack.through - stream.confirmed).toInt()
        }
    }

    fun confirm(
        stream: SettlementStream,
        through: Long,
        issued: Long,
    ) {
        stream.issued = maxOf(stream.issued, issued)
        stream.confirmed = maxOf(stream.confirmed, through)
        if (stream.pendingAck?.through?.let { it <= stream.confirmed } == true) stream.clearPendingAck()
        transmission.releaseThrough(stream, stream.confirmed)
    }

    fun record(
        now: Long,
        force: Boolean,
    ): Int {
        var request = pending
        if (request == null) {
            val stream =
                streams.firstOrNull {
                    it.failure == null && it.pendingAck != null && !it.needsIssuedRefresh && (
                        force || it.ackCount >= limits.ackBatchSize || now - it.ackSince >= limits.ackDelayNs ||
                            (!transmission.hasFlights && it.batchIndex == it.batch.size)
                    )
                } ?: return 0
            val ack = checkNotNull(stream.pendingAck)
            request = PendingSettlementAck(stream, stream.epoch, ack, transport.newFrame(SplitResultDeliveryCommand.RecordAck(ack), now))
            pending = request
        }
        return if (request.frame.accepted) 0 else transport.offerMatching(request.frame, now)
    }

    fun toPreserve(stream: SettlementStream): MatchingFundsSettledAck? =
        listOfNotNull(
            stream.pendingAck.takeUnless { stream.needsIssuedRefresh },
            pending?.takeIf { it.stream === stream }?.ack,
        ).maxByOrNull { it.through }

    fun clearRequest(stream: SettlementStream) {
        if (pending?.stream === stream) pending = null
    }
}
