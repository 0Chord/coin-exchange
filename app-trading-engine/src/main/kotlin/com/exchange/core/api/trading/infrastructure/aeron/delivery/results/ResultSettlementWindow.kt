package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply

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
    private val transmission = ResultTransmission(configuration, source, limits, transport, streams)
    private val acknowledgements = SettlementAcknowledgements(limits, streams, transport, transmission, nanoTime)
    private val reads = ResultReadQueue(source, limits, streams, transport::acceptsResultStream)
    private val readProcessor = ResultReadProcessor(limits, acknowledgements, ::failStream)
    private var progressRequest: FundsProgressQuery? = null
    var generation: Long? = null
        private set
    val inFlightEntries: Int get() = transmission.inFlightEntries
    val acknowledgementsFlushed: Boolean get() = acknowledgements.flushed

    fun startGeneration(active: Long?) {
        check(generation == null)
        generation = active
    }

    fun timedOut(now: Long): Boolean =
        transmission.timedOut(now) ||
            acknowledgements.pending?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            progressRequest?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true ||
            reads.pending?.let { now - it.createdAt >= limits.attemptTimeoutNs } == true

    fun transfer(now: Long): Int {
        var work = receiveResultRead(now)
        work += recordSettlementAck(now, force = false)
        work += verifyFundsProgress(now)
        work += reads.refreshResultIssuance(now, generation)
        work += transmission.sendResults(now, generation)
        work += reads.readNextResults(now, generation, transmission.hasPreparedBatch, inFlightEntries)
        return work
    }

    fun receiveFunds(reply: SplitResultDeliveryReply) {
        val progress = progressRequest
        if (progress != null && progress.frame.correlation == reply.correlationId) {
            receiveProgress(progress, reply)
            return
        }
        val flight = transmission[reply.correlationId] ?: return
        val stream = flight.stream
        if (stream.epoch != flight.epoch || stream.failure != null) return
        when (reply.code) {
            "APPLIED", "DUPLICATE", "PRUNED" -> receiveApplied(flight, reply)
            "GAP" -> receiveGap(flight, reply)
            "NOT_READY" -> receiveNotReady(flight, reply)
            else -> failStream(stream, "funds result delivery stopped: ${reply.code}")
        }
    }

    private fun receiveApplied(
        flight: ResultFlight,
        reply: SplitResultDeliveryReply,
    ) {
        val stream = flight.stream
        val ack = reply.ack
        if (ack == null || ack.stream != stream.identity || ack.context != stream.context || ack.through < flight.lastSequence) {
            failStream(stream, "funds result reply has an invalid cumulative ACK")
            return
        }
        acknowledgements.acceptOrRefresh(stream, ack)
        stream.busyDelay = 0
    }

    private fun receiveGap(
        flight: ResultFlight,
        reply: SplitResultDeliveryReply,
    ) {
        val stream = flight.stream
        val expected = reply.expectedSequence
        if (expected == null || expected <= 0 || expected > flight.firstSequence) {
            failStream(stream, "funds result GAP has an invalid expected sequence")
            return
        }
        resetStream(stream, expected, nanoTime(), preserveAck = true)
        stream.gap = expected
    }

    private fun receiveNotReady(
        flight: ResultFlight,
        reply: SplitResultDeliveryReply,
    ) {
        val stream = flight.stream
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
            acknowledgements.acceptOrRefresh(stream, ack)
            retryStream(stream, blocked)
        }
    }

    fun receiveRecordedAck(reply: SplitResultDeliveryReply) {
        val request = acknowledgements.pending ?: return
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
        acknowledgements.confirm(stream, ack.through, issued)
        acknowledgements.clearRequest(stream)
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
        acknowledgements.acceptOrRefresh(stream, ack)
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
        readProcessor.apply(request, result, now)
        return 1
    }

    fun recordSettlementAck(
        now: Long,
        force: Boolean,
    ): Int {
        if (!transport.ready || source.activeResultGeneration() != generation) return 0
        return acknowledgements.record(now, force)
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

    private fun resetStream(
        stream: SettlementStream,
        cursor: Long?,
        retryAt: Long?,
        preserveAck: Boolean = false,
    ) {
        val ack = if (preserveAck) acknowledgements.toPreserve(stream) else null
        stream.epoch++
        transmission.releaseThrough(stream, Long.MAX_VALUE)
        reads.cancel(stream)
        transmission.discardPrepared(stream)
        acknowledgements.clearRequest(stream)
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
        transmission.clear()
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
