package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus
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
    private val streams =
        configuration.matchingDeclaration.markets.map {
            OrderDispatchStream(configuration.dispatchConfiguration.stream(it.market.marketId))
        }
    private val payloadByteBudget = limits.maxInFlightBytes - configuration.orderDeliveryControlReserve()
    private val payloadEntryLimit = limits.maxInFlightEntries - if (configuration.matchingDeclarations.size > 1) 1 else 0
    private val flights = linkedMapOf<Long, OrderFlight>()
    private var inFlightBytes = 0L
    private var inFlightEntries = 0
    private var read: PendingOrderRead? = null
    private var prepared: PreparedOrderDispatch? = null
    private var ackRequest: PendingOrderAck? = null
    var generation: Long? = null
        private set
    private var nextStream = 0

    val acknowledgementsFlushed: Boolean get() = ackRequest == null && streams.all { it.pendingAck == null }

    fun startGeneration(active: Long?) {
        check(generation == null)
        generation = active
    }

    fun isCurrentGeneration(): Boolean = generation != null && source.activeGeneration() == generation

    fun timedOut(now: Long): Boolean =
        flights.values.any { now - it.sentAt >= limits.attemptTimeoutNs } ||
            ackRequest?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            prepared?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            read?.let { now - it.createdAt >= limits.attemptTimeoutNs } == true

    fun transfer(now: Long): Int {
        var work = consumeRead(now)
        work += flushAck(now, force = false)
        work += offerBatch(now)
        work += scheduleRead(now)
        return work
    }

    fun receiveMatching(reply: SplitOrderDeliveryReply) {
        val flight = flights[reply.correlationId] ?: return
        val stream = flight.stream
        if (stream.epoch != flight.epoch || stream.failure != null) return
        when (reply.code) {
            "APPLIED", "DUPLICATE", "PRUNED" -> {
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

            "BUSY" -> {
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
                        val submittedAck = ackRequest?.takeIf { it.stream === stream }?.ack?.through ?: 0L
                        val knownApplied = maxOf(stream.confirmed, stream.pendingAck?.through ?: 0L, submittedAck)
                        minOf(blocked, after(knownApplied) ?: blocked)
                    } else {
                        after(stream.confirmed)
                    }
                resetStream(stream, cursor, nanoTime() + delay, preserveAck = true)
                stream.busyDelay = delay
                if (configuration.transferBatchEnabled) stream.probeThrough = target
            }

            "GAP" -> {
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

            else -> {
                failStream(stream, "matching delivery stopped: ${reply.code}")
            }
        }
    }

    private fun validMatchingAck(
        flight: OrderFlight,
        ack: FundsMatchingAppliedAck,
    ): Boolean = ack.stream == flight.stream.identity && ack.context == flight.input.context && ack.through <= flight.stream.issued

    private fun rememberMatchingAck(
        stream: OrderDispatchStream,
        ack: FundsMatchingAppliedAck,
    ) {
        removeFlights(stream) { it.through <= ack.through }
        val previous = stream.pendingAck
        val known = maxOf(stream.confirmed, previous?.through ?: 0)
        if (ack.through <= known) return
        if (previous == null) stream.ackSince = nanoTime()
        stream.pendingAck = ack
        val count = minOf(limits.ackBatchSize.toLong(), ack.through - known).toInt()
        stream.ackCount = minOf(limits.ackBatchSize, stream.ackCount + count)
    }

    fun receiveSourceAck(reply: SplitOrderDeliveryReply) {
        val request = ackRequest ?: return
        if (request.frame.correlation != reply.correlationId || request.stream.epoch != request.epoch) return
        val stream = request.stream
        val ack = reply.ack
        if (reply.code != "ACKNOWLEDGED" || ack == null || ack.stream != stream.identity || ack.context != request.ack.context ||
            ack.through < request.ack.through || ack.through > stream.issued
        ) {
            failStream(stream, "source rejected or returned an invalid matching ACK: ${reply.code}")
            return
        }
        stream.confirmed = maxOf(stream.confirmed, ack.through)
        if (stream.pendingAck?.through?.let { it <= stream.confirmed } == true) clearPendingAck(stream)
        inFlightBytes -= request.frame.bytes.size
        ackRequest = null
    }

    private fun consumeRead(now: Long): Int {
        val request = read ?: return 0
        if (!request.result.isDone) return 0
        read = null
        val stream = request.stream
        if (request.epoch != stream.epoch || source.activeGeneration() != generation) return 1
        val result =
            try {
                request.result.join()
            } catch (error: Exception) {
                failStream(stream, "source dispatch read failed: ${error.cause?.message ?: error.message}")
                return 1
            }
        if (result.matchingAppliedThrough > result.issued || result.issued < stream.issued) {
            failStream(stream, "source dispatch read moved its durable prefix backwards")
            return 1
        }
        stream.confirmed = maxOf(stream.confirmed, result.matchingAppliedThrough)
        stream.issued = result.issued
        if (stream.pendingAck?.through?.let { it <= stream.confirmed } == true) clearPendingAck(stream)
        if (!stream.gapRecovery && request.from <= stream.confirmed && result.status == FundsDispatchReadStatus.BATCH) {
            stream.cursor = after(stream.confirmed)
            return 1
        }
        when (result.status) {
            FundsDispatchReadStatus.PRUNED -> {
                if (stream.gapRecovery) {
                    failStream(stream, "matching requires source payload that was already pruned")
                } else {
                    stream.cursor = after(stream.confirmed)
                }
            }

            FundsDispatchReadStatus.BATCH -> {
                var expected: Long? = request.from
                var bytes = 0L
                for (input in result.entries) {
                    if (input.stream != stream.identity || input.dispatchSequence != expected || input.dispatchSequence > stream.issued) {
                        failStream(stream, "source dispatch batch is not a continuous configured stream")
                        return 1
                    }
                    bytes = Math.addExact(bytes, input.dispatchCanonicalBytes)
                    expected = after(input.dispatchSequence)
                }
                if (result.entries.size > request.maxEntries || bytes > limits.maxReadBytes ||
                    result.nextSequence != expected
                ) {
                    failStream(stream, "source dispatch read exceeded its bounds or cursor contract")
                    return 1
                }
                stream.batch = result.entries
                stream.batchIndex = 0
                stream.batchNext = result.nextSequence
                stream.gapRecovery = false
                if (result.entries.isEmpty()) stream.retryAt = now + limits.busyMinDelayNs
            }

            FundsDispatchReadStatus.BATCH_TOO_SMALL -> {
                failStream(stream, "dispatch read byte limit cannot retain one source order: requiredBytes=${result.requiredBytes}")
            }

            else -> {
                failStream(stream, "source dispatch query failed: ${result.status}")
            }
        }
        return 1
    }

    private fun scheduleRead(now: Long): Int {
        if (read != null || prepared != null || streams.any { it.batchIndex < it.batch.size } ||
            inFlightEntries + (if (ackRequest == null) 0 else 1) >= limits.maxInFlightEntries
        ) {
            return 0
        }
        repeat(streams.size) {
            val stream = streams[nextStream]
            nextStream = (nextStream + 1) % streams.size
            val cursor = stream.cursor
            if (stream.probeThrough != null && flights.values.any { it.stream === stream }) return@repeat
            if (stream.failure == null && cursor != null && stream.retryAt?.let { now - it >= 0 } != false) {
                val maxEntries = if (stream.probeThrough != null) 1 else limits.maxReadEntries
                val future =
                    source.readDispatch(
                        checkNotNull(generation),
                        stream.identity,
                        cursor,
                        maxEntries,
                        limits.maxReadBytes,
                    )
                read = PendingOrderRead(stream, stream.epoch, cursor, maxEntries, now, future)
                return 1
            }
        }
        return 0
    }

    private fun offerBatch(now: Long): Int {
        var work = 0
        repeat(minOf(limits.maxReadEntries, SplitOrderDeliveryCodec.MAX_BATCH_ENTRIES)) {
            if (source.activeGeneration() != generation || !transport.ready) return work
            val available =
                minOf(payloadEntryLimit, limits.maxInFlightEntries - if (ackRequest == null) 0 else 1) - inFlightEntries
            if (available <= 0) return work
            var item = prepared
            if (item == null) {
                val stream = streams.firstOrNull { it.failure == null && it.batchIndex < it.batch.size } ?: return work
                val maxEntries = if (configuration.transferBatchEnabled) minOf(available, SplitOrderDeliveryCodec.MAX_BATCH_ENTRIES) else 1
                val byteBudget = payloadByteBudget - inFlightBytes
                if (byteBudget <= 0) return work
                item = transport.prepareDispatch(stream, maxEntries, byteBudget, now) ?: return work
                prepared = item
            }
            val frame = item.frame
            if (item.entryCount > available || frame.bytes.size > payloadByteBudget - inFlightBytes) return work
            val offered = transport.offerMatching(frame, now)
            work += offered
            if (!frame.accepted || prepared !== item) return work
            val first = item.stream.batch[item.stream.batchIndex]
            val through = item.stream.batch[item.stream.batchIndex + item.entryCount - 1].dispatchSequence
            flights[frame.correlation] = OrderFlight(item.stream, first, through, item.stream.epoch, frame.bytes.size, now)
            inFlightBytes += frame.bytes.size
            inFlightEntries += item.entryCount
            item.stream.batchIndex += item.entryCount
            if (item.stream.batchIndex == item.stream.batch.size) {
                item.stream.cursor = item.stream.batchNext
                item.stream.batch = emptyList()
                item.stream.batchIndex = 0
            }
            prepared = null
        }
        return work
    }

    fun flushAck(
        now: Long,
        force: Boolean,
    ): Int {
        if (!transport.ready || source.activeGeneration() != generation) return 0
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

    private fun removeFlights(
        stream: OrderDispatchStream,
        predicate: (OrderFlight) -> Boolean = { true },
    ) {
        val iterator = flights.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.stream === stream && predicate(entry.value)) {
                inFlightBytes -= entry.value.bytes
                inFlightEntries -= entry.value.entryCount
                iterator.remove()
            }
        }
    }

    private fun resetStream(
        stream: OrderDispatchStream,
        cursor: Long?,
        retryAt: Long?,
        preserveAck: Boolean = false,
    ) {
        val confirmedMatchingAck =
            if (preserveAck) {
                listOfNotNull(stream.pendingAck, ackRequest?.takeIf { it.stream === stream }?.ack).maxByOrNull { it.through }
            } else {
                null
            }
        stream.epoch++
        removeFlights(stream)
        if (read?.stream === stream) {
            read?.result?.cancel(false)
            read = null
        }
        if (prepared?.stream === stream) prepared = null
        if (ackRequest?.stream === stream) {
            ackRequest?.takeIf { it.frame.accepted }?.let { inFlightBytes -= it.frame.bytes.size }
            ackRequest = null
        }
        stream.batch = emptyList()
        stream.batchIndex = 0
        stream.cursor = cursor
        stream.retryAt = retryAt
        stream.probeThrough = null
        stream.gapRecovery = false
        clearPendingAck(stream)
        if (confirmedMatchingAck != null && confirmedMatchingAck.through > stream.confirmed) {
            stream.pendingAck = confirmedMatchingAck
            stream.ackCount = limits.ackBatchSize
            stream.ackSince = nanoTime()
        }
    }

    private fun clearPendingAck(stream: OrderDispatchStream) {
        stream.pendingAck = null
        stream.ackCount = 0
        stream.ackSince = 0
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
        flights.clear()
        inFlightBytes = 0
        inFlightEntries = 0
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
