package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck

/** 자금 로그에서 읽은 주문과 매칭을 마친 주문의 누적 ACK를 세대별로 추적한다. */
internal class OrderDispatchWindow(
    private val configuration: SplitTradingConfiguration,
    private val source: FundsDispatchSource,
    private val limits: FundsOrderDeliveryLimits,
    private val transport: FundsOrderDeliveryTransport,
    private val nanoTime: () -> Long,
    private val onFailure: (String) -> Unit,
) {
    private val configured = configuration.matchingDeclaration.markets.associateBy { it.market.marketId }
    private val streams =
        configuration.matchingDeclaration.markets.map {
            OrderDispatchStream(configuration.dispatchConfiguration.stream(it.market.marketId))
        }
    private val transmission = OrderTransmission(configuration, source, limits, transport, streams)
    private val reader = OrderDispatchReader(source, limits, streams, transmission, ::failStream)
    var generation: Long? = null
        private set

    val acknowledgementsFlushed: Boolean get() = transmission.acknowledgementsFlushed

    fun startGeneration(active: Long?) {
        check(generation == null)
        generation = active
    }

    fun isCurrentGeneration(): Boolean = generation != null && source.activeGeneration() == generation

    fun timedOut(now: Long): Boolean = transmission.timedOut(now) || reader.timedOut(now)

    fun transfer(now: Long): Int {
        var work = reader.consumeRead(now, generation)
        work += flushAck(now, force = false)
        work += transmission.offerBatch(now, generation)
        work += reader.scheduleRead(now, generation)
        return work
    }

    fun receiveMatching(reply: SplitOrderDeliveryReply) {
        val flight = transmission[reply.correlationId] ?: return
        val stream = flight.stream
        if (stream.epoch != flight.epoch || stream.failure != null) return
        when (reply.code) {
            "APPLIED", "DUPLICATE", "PRUNED" -> receiveApplied(flight, reply)
            "BUSY" -> receiveBusy(flight, reply)
            "GAP" -> receiveGap(flight, reply)
            else -> failStream(stream, "matching delivery stopped: ${reply.code}")
        }
    }

    private fun receiveApplied(
        flight: OrderFlight,
        reply: SplitOrderDeliveryReply,
    ) {
        val stream = flight.stream
        val ack = reply.ack
        if (ack == null || !validMatchingAck(flight, ack) || ack.through < flight.through) {
            failStream(stream, "matching reply has an invalid cumulative ACK")
            return
        }
        rememberMatchingAck(stream, ack)
        stream.busyDelay = 0
        stream.probeThrough?.let { target ->
            if (ack.through >= target) stream.probeThrough = null
            stream.cursor = after(ack.through)
        }
    }

    private fun receiveBusy(
        flight: OrderFlight,
        reply: SplitOrderDeliveryReply,
    ) {
        val stream = flight.stream
        val first = flight.input.dispatchSequence
        val blocked = reply.expectedSequence ?: first
        val ack = reply.ack
        if ((flight.entryCount > 1 && reply.expectedSequence == null) ||
            blocked !in first..flight.through ||
            (blocked == first && ack != null) ||
            (blocked > first && (ack == null || !validMatchingAck(flight, ack) || ack.through != blocked - 1))
        ) {
            failStream(stream, "matching BUSY has an invalid applied prefix")
            return
        }
        if (ack != null) rememberMatchingAck(stream, ack)
        val delay = if (stream.busyDelay == 0L) limits.busyMinDelayNs else minOf(limits.busyMaxDelayNs, stream.busyDelay * 2)
        val target = maxOf(stream.probeThrough ?: blocked, blocked)
        val cursor =
            if (configuration.transferBatchEnabled) {
                val submittedAck = transmission.submittedAck(stream)?.through ?: 0L
                val knownApplied = maxOf(stream.confirmed, stream.pendingAck?.through ?: 0L, submittedAck)
                minOf(blocked, after(knownApplied) ?: blocked)
            } else {
                after(stream.confirmed)
            }
        resetStream(stream, cursor, nanoTime() + delay, preserveAck = true)
        stream.busyDelay = delay
        if (configuration.transferBatchEnabled) stream.probeThrough = target
    }

    private fun receiveGap(
        flight: OrderFlight,
        reply: SplitOrderDeliveryReply,
    ) {
        val stream = flight.stream
        val expected = reply.expectedSequence
        if (expected == null || expected <= stream.confirmed || expected > flight.input.dispatchSequence) {
            failStream(stream, "matching GAP conflicts with the durable source prefix")
            return
        }
        val probeThrough = stream.probeThrough
        resetStream(stream, expected, nanoTime())
        stream.probeThrough = probeThrough
        stream.gapRecovery = true
    }

    private fun validMatchingAck(
        flight: OrderFlight,
        ack: FundsMatchingAppliedAck,
    ): Boolean =
        ack.stream == flight.stream.identity && ack.context == configured[ack.stream.marketId] &&
            ack.context.accepts(flight.input.context) && ack.through <= flight.stream.issued

    private fun rememberMatchingAck(
        stream: OrderDispatchStream,
        ack: FundsMatchingAppliedAck,
    ) {
        transmission.releaseThrough(stream, ack.through)
        val previous = stream.pendingAck
        val known = maxOf(stream.confirmed, previous?.through ?: 0)
        if (ack.through <= known) return
        if (previous == null) stream.ackSince = nanoTime()
        stream.pendingAck = ack
        val count = minOf(limits.ackBatchSize.toLong(), ack.through - known).toInt()
        stream.ackCount = minOf(limits.ackBatchSize, stream.ackCount + count)
    }

    fun receiveSourceAck(reply: SplitOrderDeliveryReply) {
        val request = transmission.ackRequest ?: return
        if (request.frame.correlation != reply.correlationId || request.stream.epoch != request.epoch) return
        val stream = request.stream
        val ack = reply.ack
        if (reply.code != "ACKNOWLEDGED" || ack == null || ack.stream != stream.identity || ack.context != request.ack.context ||
            ack.through < request.ack.through || ack.through > stream.issued
        ) {
            failStream(stream, "source rejected or returned an invalid matching ACK: ${reply.code}")
            return
        }
        stream.confirm(ack.through)
        transmission.completeAck()
    }

    fun flushAck(
        now: Long,
        force: Boolean,
    ): Int {
        if (!transport.ready || source.activeGeneration() != generation) return 0
        return transmission.flushAck(now, force)
    }

    private fun resetStream(
        stream: OrderDispatchStream,
        cursor: Long?,
        retryAt: Long?,
        preserveAck: Boolean = false,
    ) {
        val confirmedMatchingAck =
            if (preserveAck) {
                listOfNotNull(stream.pendingAck, transmission.submittedAck(stream)).maxByOrNull { it.through }
            } else {
                null
            }
        stream.epoch++
        transmission.releaseThrough(stream, Long.MAX_VALUE)
        reader.cancel(stream)
        transmission.discardPending(stream)
        stream.batch = emptyList()
        stream.batchIndex = 0
        stream.cursor = cursor
        stream.retryAt = retryAt
        stream.probeThrough = null
        stream.gapRecovery = false
        stream.clearPendingAck()
        if (confirmedMatchingAck != null && confirmedMatchingAck.through > stream.confirmed) {
            stream.pendingAck = confirmedMatchingAck
            stream.ackCount = limits.ackBatchSize
            stream.ackSince = nanoTime()
        }
    }

    private fun failStream(
        stream: OrderDispatchStream,
        reason: String,
    ) {
        resetStream(stream, null, 0)
        stream.failure = reason
        onFailure(reason)
    }

    fun retryAt(deadline: Long) {
        for (stream in streams) resetStream(stream, 1, deadline)
    }

    fun clear() {
        generation = null
        for (stream in streams) {
            resetStream(stream, 1, null)
            stream.confirmed = 0
            stream.issued = 0
            stream.busyDelay = 0
            stream.failure = null
        }
        transmission.clear()
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
