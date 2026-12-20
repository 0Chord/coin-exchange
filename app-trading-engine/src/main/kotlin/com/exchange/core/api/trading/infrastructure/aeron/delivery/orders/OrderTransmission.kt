package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck

/** 주문과 자금에 돌려줄 ACK는 같은 전송 한도를 사용한다. */
internal class OrderTransmission(
    private val configuration: SplitTradingConfiguration,
    private val source: FundsDispatchSource,
    private val limits: FundsOrderDeliveryLimits,
    private val transport: FundsOrderDeliveryTransport,
    private val streams: List<OrderDispatchStream>,
) {
    private val payloadByteBudget = limits.maxInFlightBytes - configuration.orderDeliveryControlReserve()
    private val payloadEntryLimit = limits.maxInFlightEntries - if (configuration.matchingDeclarations.size > 1) 1 else 0
    private val flights = linkedMapOf<Long, OrderFlight>()
    private var inFlightBytes = 0L
    private var inFlightEntries = 0
    private var prepared: PreparedOrderDispatch? = null
    var ackRequest: PendingOrderAck? = null
        private set

    private val ackSlots: Int get() = if (ackRequest == null) 0 else 1
    val canRead: Boolean get() = prepared == null && inFlightEntries + ackSlots < limits.maxInFlightEntries
    val acknowledgementsFlushed: Boolean get() = ackRequest == null && streams.all { it.pendingAck == null }

    operator fun get(correlation: Long): OrderFlight? = flights[correlation]

    fun submittedAck(stream: OrderDispatchStream): FundsMatchingAppliedAck? = ackRequest?.takeIf { it.stream === stream }?.ack

    fun hasFlight(stream: OrderDispatchStream): Boolean = flights.values.any { it.stream === stream }

    fun timedOut(now: Long): Boolean =
        flights.values.any { now - it.sentAt >= limits.attemptTimeoutNs } ||
            ackRequest?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            prepared?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true

    fun offerBatch(
        now: Long,
        generation: Long?,
    ): Int {
        var work = 0
        repeat(minOf(limits.maxReadEntries, SplitOrderDeliveryCodec.MAX_BATCH_ENTRIES)) {
            if (source.activeGeneration() != generation || !transport.ready) return work
            val available = minOf(payloadEntryLimit, limits.maxInFlightEntries - ackSlots) - inFlightEntries
            if (available <= 0) return work
            val item = prepared ?: prepareBatch(available, now) ?: return work
            val frame = item.frame
            if (item.entryCount > available || frame.bytes.size > payloadByteBudget - inFlightBytes) return work
            val offered = transport.offerMatching(frame, now)
            work += offered
            if (!frame.accepted || prepared !== item) return work
            recordSent(item, now)
        }
        return work
    }

    private fun prepareBatch(
        available: Int,
        now: Long,
    ): PreparedOrderDispatch? {
        val stream = streams.firstOrNull { it.failure == null && it.batchIndex < it.batch.size } ?: return null
        val maxEntries = if (configuration.transferBatchEnabled) minOf(available, SplitOrderDeliveryCodec.MAX_BATCH_ENTRIES) else 1
        val byteBudget = payloadByteBudget - inFlightBytes
        if (byteBudget <= 0) return null
        val item = transport.prepareDispatch(stream, maxEntries, byteBudget, now) ?: return null
        prepared = item
        return item
    }

    private fun recordSent(
        item: PreparedOrderDispatch,
        now: Long,
    ) {
        val frame = item.frame
        val first = item.stream.batch[item.stream.batchIndex]
        val through = item.stream.batch[item.stream.batchIndex + item.entryCount - 1].dispatchSequence
        flights[frame.correlation] = OrderFlight(item.stream, first, through, item.stream.epoch, frame.bytes.size, now)
        inFlightBytes += frame.bytes.size
        inFlightEntries += item.entryCount
        item.stream.advanceBatch(item.entryCount)
        prepared = null
    }

    fun flushAck(
        now: Long,
        force: Boolean,
    ): Int {
        var request = ackRequest
        if (request == null) {
            val stream =
                streams.firstOrNull {
                    it.failure == null && it.pendingAck != null && (
                        force || it.ackCount >= limits.ackBatchSize ||
                            now - it.ackSince >= limits.ackDelayNs || (flights.isEmpty() && it.batchIndex == it.batch.size)
                    )
                } ?: return 0
            val ack = checkNotNull(stream.pendingAck)
            request = PendingOrderAck(stream, stream.epoch, ack, transport.frame(SplitOrderDeliveryCommand.RecordAck(ack), now))
            ackRequest = request
        }
        if (request.frame.accepted) return 0
        if (inFlightEntries >= limits.maxInFlightEntries || request.frame.bytes.size > limits.maxInFlightBytes - inFlightBytes) return 0
        val work = transport.offerFunds(request.frame, now)
        if (request.frame.accepted && ackRequest === request) inFlightBytes += request.frame.bytes.size
        return work
    }

    fun completeAck() {
        val request = checkNotNull(ackRequest)
        inFlightBytes -= request.frame.bytes.size
        ackRequest = null
    }

    fun releaseThrough(
        stream: OrderDispatchStream,
        through: Long,
    ) {
        val iterator = flights.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.stream === stream && entry.value.through <= through) {
                inFlightBytes -= entry.value.bytes
                inFlightEntries -= entry.value.entryCount
                iterator.remove()
            }
        }
    }

    fun discardPending(stream: OrderDispatchStream) {
        if (prepared?.stream === stream) prepared = null
        if (ackRequest?.stream === stream) {
            ackRequest?.takeIf { it.frame.accepted }?.let { inFlightBytes -= it.frame.bytes.size }
            ackRequest = null
        }
    }

    fun clear() {
        prepared = null
        ackRequest = null
        flights.clear()
        inFlightBytes = 0
        inFlightEntries = 0
    }
}
