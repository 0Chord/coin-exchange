package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultReadStatus

/** 1세대에서 읽은 체결 결과와 자금 정산 확인을 관리한다. 재접속하면 각 스트림의 원본에서 다시 읽는다. */
internal class ResultSettlementWindow(
    configuration: SplitTradingConfiguration,
    private val source: MatchingResultSource,
    private val limits: MatchingResultDeliveryLimits,
    private val transport: MatchingResultDeliveryTransport,
    private val nanoTime: () -> Long,
    private val onFailure: (String) -> Unit,
    private val reconnect: (Long, String) -> Unit,
) {
    private val streams =
        configuration.matchingConfiguration.markets.map {
            SettlementStream(configuration.matchingConfiguration.resultStream(it.market.marketId), it)
        }
    private val resultByteBudget = limits.maxInFlightBytes - limits.controlReserve(configuration)
    private val flights = linkedMapOf<Long, ResultFlight>()
    private var resultBytes = 0L
    var inFlightEntries = 0
        private set
    private val reads = ResultReadQueue(source, limits, streams)
    private val batches = ResultBatchEncoder(configuration, transport)
    private var prepared: PreparedResultBatch? = null
    private var ackRequest: PendingSettlementAck? = null
    private var progressRequest: FundsProgressQuery? = null
    var generation: Long? = null
        private set

    val acknowledgementsFlushed: Boolean get() = ackRequest == null && streams.all { it.pendingAck == null }

    fun startGeneration(active: Long?) {
        check(generation == null)
        generation = active
    }

    fun timedOut(now: Long): Boolean =
        flights.values.any { now - it.sentAt >= limits.attemptTimeoutNs } ||
            ackRequest?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            progressRequest?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            prepared?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            reads.pending?.let { now - it.createdAt >= limits.attemptTimeoutNs } == true

    fun transfer(now: Long): Int {
        var work = receiveResultRead(now)
        work += recordSettlementAck(now, force = false)
        work += verifyFundsProgress(now)
        work += reads.refreshResultIssuance(now, generation)
        work += sendResults(now)
        work += reads.readNextResults(now, generation, prepared != null, inFlightEntries)
        return work
    }

    fun receiveFunds(reply: SplitResultDeliveryReply) {
        val progress = progressRequest
        if (progress != null && progress.frame.correlation == reply.correlationId) {
            receiveProgress(progress, reply)
            return
        }
        val flight = flights[reply.correlationId] ?: return
        val stream = flight.stream
        if (stream.epoch != flight.epoch || stream.failure != null) return
        when (reply.code) {
            "APPLIED", "DUPLICATE", "PRUNED" -> {
                val ack = reply.ack
                if (ack == null || ack.stream != stream.identity || ack.context != stream.context || ack.through < flight.lastSequence) {
                    failStream(stream, "funds result reply has an invalid cumulative ACK")
                    return
                }
                acceptOrRefreshAck(stream, ack)
                stream.busyDelay = 0
            }

            "GAP" -> {
                val expected = reply.expectedSequence
                if (expected == null || expected <= 0 || expected > flight.firstSequence) {
                    failStream(stream, "funds result GAP has an invalid expected sequence")
                    return
                }
                resetStream(stream, expected, nanoTime(), preserveAck = true)
                stream.gap = expected
            }

            "NOT_READY" -> {
                val ack = reply.ack
                val blocked = reply.expectedSequence
                if (ack == null) {
                    if (blocked != null && blocked != flight.firstSequence) {
                        failStream(stream, "funds result capacity reply skips a result without an ACK")
                        return
                    }
                    retryStream(stream)
                } else {
                    if (blocked == null || blocked !in flight.firstSequence..flight.lastSequence ||
                        ack.stream != stream.identity || ack.context != stream.context ||
                        ack.through < flight.firstSequence || ack.through != blocked - 1
                    ) {
                        failStream(stream, "funds result capacity reply has an invalid partial ACK")
                        return
                    }
                    acceptOrRefreshAck(stream, ack)
                    retryStream(stream, blocked)
                }
            }

            else -> {
                failStream(stream, "funds result delivery stopped: ${reply.code}")
            }
        }
    }

    private fun acceptOrRefreshAck(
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
        removeFlights(stream) { it.lastSequence <= ack.through }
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

    fun receiveRecordedAck(reply: SplitResultDeliveryReply) {
        val request = ackRequest ?: return
        val stream = request.stream
        if (request.frame.correlation != reply.correlationId || stream.epoch != request.epoch) return
        if (reply.code == "NOT_READY") {
            reconnect(nanoTime(), "matching result ACK peer is not ready")
            return
        }
        val ack = reply.ack
        val issued = reply.resultIssued
        if (reply.code != "ACKNOWLEDGED" || ack == null || ack.stream != stream.identity || ack.context != stream.context ||
            ack.through < request.ack.through || issued == null || issued < 0 || ack.through > issued
        ) {
            failStream(stream, "matching rejected or returned an invalid settlement ACK: ${reply.code}")
            return
        }
        stream.issued = maxOf(stream.issued, issued)
        stream.confirmed = maxOf(stream.confirmed, ack.through)
        if (stream.pendingAck?.through?.let { it <= stream.confirmed } == true) stream.clearPendingAck()
        removeFlights(stream) { it.lastSequence <= stream.confirmed }
        ackRequest = null
    }

    private fun receiveProgress(
        request: FundsProgressQuery,
        reply: SplitResultDeliveryReply,
    ) {
        val stream = request.stream
        if (request.epoch != stream.epoch) return
        progressRequest = null
        if (reply.code == "NOT_READY") {
            stream.retryAt = nanoTime() + limits.busyMinDelayNs
            return
        }
        val ack = reply.ack
        if (reply.code != "PROGRESS" || ack == null || ack.stream != stream.identity || ack.context != stream.context ||
            ack.through < request.expected || ack.through < stream.confirmed
        ) {
            failStream(stream, "funds progress is behind an already pruned matching result")
            return
        }
        stream.needsProgress = false
        stream.gap = null
        stream.cursor = after(maxOf(stream.confirmed, ack.through))
        acceptOrRefreshAck(stream, ack)
    }

    private fun receiveResultRead(now: Long): Int {
        val request = reads.takeCompleted() ?: return 0
        val stream = request.stream
        if (request.epoch != stream.epoch || source.activeResultGeneration() != generation) return 1
        val result =
            try {
                request.result.join()
            } catch (error: Exception) {
                failStream(stream, "source result read failed: ${error.cause?.message ?: error.message}")
                return 1
            }
        if (result.fundsSettledThrough < 0 || result.resultIssued < 0 || result.fundsSettledThrough > result.resultIssued) {
            failStream(stream, "source result read has an invalid durable prefix")
            return 1
        }
        stream.confirmed = maxOf(stream.confirmed, result.fundsSettledThrough)
        stream.issued = maxOf(stream.issued, result.resultIssued)
        if (stream.pendingAck?.through?.let { it <= stream.confirmed } == true) stream.clearPendingAck()
        removeFlights(stream) { it.lastSequence <= stream.confirmed }
        if (request.metadataThrough != null) {
            verifyIssuance(stream, result, request.metadataThrough)
            return 1
        }
        when (result.status) {
            MatchingResultReadStatus.PRUNED -> {
                if (request.from > result.fundsSettledThrough || result.entries.isNotEmpty() ||
                    result.nextSequence != after(result.fundsSettledThrough)
                ) {
                    failStream(stream, "source pruned result read has an invalid cursor")
                } else if (stream.gap != null) {
                    stream.needsProgress = true
                } else {
                    stream.cursor = after(stream.confirmed)
                }
            }

            MatchingResultReadStatus.BATCH -> {
                receiveBatch(stream, result, request.from, now)
            }

            MatchingResultReadStatus.BATCH_TOO_SMALL -> {
                failStream(stream, "result read byte limit cannot retain one source result: requiredBytes=${result.requiredBytes}")
            }

            else -> {
                failStream(stream, "source result query failed: ${result.status}")
            }
        }
        return 1
    }

    private fun verifyIssuance(
        stream: SettlementStream,
        result: MatchingResultRead,
        through: Long,
    ) {
        if (result.status !in
            setOf(MatchingResultReadStatus.BATCH, MatchingResultReadStatus.PRUNED, MatchingResultReadStatus.BATCH_TOO_SMALL) ||
            result.entries.isNotEmpty()
        ) {
            failStream(stream, "source result metadata query failed: ${result.status}")
            return
        }
        val candidate = stream.pendingAck.takeIf { stream.needsIssuedRefresh }
        stream.needsIssuedRefresh = false
        if (candidate != null) {
            when {
                candidate.through <= stream.issued -> acceptOrRefreshAck(stream, candidate)
                candidate.through > through -> stream.needsIssuedRefresh = true
                else -> failStream(stream, "funds result ACK exceeds current source result issuance")
            }
        }
    }

    private fun receiveBatch(
        stream: SettlementStream,
        result: MatchingResultRead,
        from: Long,
        now: Long,
    ) {
        var expected: Long? = from
        var bytes = 0L
        for (input in result.entries) {
            if (input.stream != stream.identity || input.input.context != stream.context || input.resultSequence != expected ||
                input.resultSequence > result.resultIssued
            ) {
                failStream(stream, "source result batch is not a continuous configured stream")
                return
            }
            bytes = Math.addExact(bytes, input.canonicalBytes)
            expected = after(input.resultSequence)
        }
        if (result.entries.size > limits.maxReadEntries || bytes > limits.maxReadBytes || result.nextSequence != expected) {
            failStream(stream, "source result read exceeded its bounds or cursor contract")
            return
        }
        stream.loadBatch(result, now, limits.busyMinDelayNs)
    }

    private fun sendResults(now: Long): Int {
        var work = 0
        repeat(limits.maxReadEntries) {
            if (source.activeResultGeneration() != generation || !transport.ready) return work
            val available = limits.maxInFlightEntries - inFlightEntries
            if (available <= 0) return work
            var item = prepared
            if (item == null) {
                val stream =
                    streams.firstOrNull { it.failure == null && !it.needsIssuedRefresh && it.batchIndex < it.batch.size } ?: return work
                item = batches.prepare(resultByteBudget - resultBytes, stream, now, available) ?: return work
                prepared = item
                resultBytes += item.frame.bytes.size
            }
            val offered = transport.offerFunds(item.frame, now)
            work += offered
            if (!item.frame.accepted || prepared !== item) return work
            val stream = item.stream
            val first = stream.batch[stream.batchIndex].resultSequence
            val last = stream.batch[stream.batchIndex + item.entryCount - 1].resultSequence
            flights[item.frame.correlation] = ResultFlight(stream, first, last, stream.epoch, item.frame.bytes.size, now)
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

    fun recordSettlementAck(
        now: Long,
        force: Boolean,
    ): Int {
        if (!transport.ready || source.activeResultGeneration() != generation) return 0
        var request = ackRequest
        if (request == null) {
            val stream =
                streams.firstOrNull {
                    it.failure == null && it.pendingAck != null && !it.needsIssuedRefresh && (
                        force || it.ackCount >= limits.ackBatchSize || now - it.ackSince >= limits.ackDelayNs ||
                            (flights.isEmpty() && it.batchIndex == it.batch.size)
                    )
                } ?: return 0
            val ack = checkNotNull(stream.pendingAck)
            request = PendingSettlementAck(stream, stream.epoch, ack, transport.newFrame(SplitResultDeliveryCommand.RecordAck(ack), now))
            ackRequest = request
        }
        return if (request.frame.accepted) 0 else transport.offerMatching(request.frame, now)
    }

    private fun verifyFundsProgress(now: Long): Int {
        var request = progressRequest
        if (request == null) {
            val stream =
                streams.firstOrNull {
                    it.failure == null && it.needsProgress && it.retryAt?.let { retry -> now - retry >= 0 } != false
                } ?: return 0
            request =
                FundsProgressQuery(
                    stream,
                    stream.epoch,
                    checkNotNull(stream.gap),
                    transport.newFrame(SplitResultDeliveryCommand.Progress(stream.identity, stream.context), now),
                )
            progressRequest = request
        }
        return if (request.frame.accepted) 0 else transport.offerFunds(request.frame, now)
    }

    private fun retryStream(
        stream: SettlementStream,
        from: Long? = after(stream.confirmed),
    ) {
        val delay = if (stream.busyDelay == 0L) limits.busyMinDelayNs else minOf(limits.busyMaxDelayNs, stream.busyDelay * 2)
        resetStream(stream, from, nanoTime() + delay, preserveAck = true)
        stream.busyDelay = delay
    }

    private fun removeFlights(
        stream: SettlementStream,
        predicate: (ResultFlight) -> Boolean = { true },
    ) {
        val iterator = flights.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.stream === stream && predicate(entry.value)) {
                resultBytes -= entry.value.bytes
                inFlightEntries -= entry.value.entryCount
                iterator.remove()
            }
        }
    }

    private fun resetStream(
        stream: SettlementStream,
        cursor: Long?,
        retryAt: Long?,
        preserveAck: Boolean = false,
    ) {
        val ack =
            if (preserveAck) {
                listOfNotNull(
                    stream.pendingAck.takeUnless { stream.needsIssuedRefresh },
                    ackRequest?.takeIf { it.stream === stream }?.ack,
                ).maxByOrNull { it.through }
            } else {
                null
            }
        stream.epoch++
        removeFlights(stream)
        reads.cancel(stream)
        if (prepared?.stream === stream) {
            resultBytes -= checkNotNull(prepared).frame.bytes.size
            prepared = null
        }
        if (ackRequest?.stream === stream) ackRequest = null
        if (progressRequest?.stream === stream) progressRequest = null
        stream.batch = emptyList()
        stream.batchIndex = 0
        stream.cursor = cursor
        stream.retryAt = retryAt
        stream.emptyTailCursor = null
        stream.gap = null
        stream.needsProgress = false
        stream.clearPendingAck()
        if (ack != null && ack.through > stream.confirmed) {
            stream.pendingAck = ack
            stream.ackCount = limits.ackBatchSize
            stream.ackSince = nanoTime()
        }
    }

    private fun failStream(
        stream: SettlementStream,
        reason: String,
    ) {
        resetStream(stream, null, null)
        stream.failure = reason
        onFailure(reason)
    }

    fun retryAt(deadline: Long) {
        for (stream in streams) {
            if (stream.failure == null) resetStream(stream, 1, deadline)
        }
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
        inFlightEntries = 0
        resultBytes = 0
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
