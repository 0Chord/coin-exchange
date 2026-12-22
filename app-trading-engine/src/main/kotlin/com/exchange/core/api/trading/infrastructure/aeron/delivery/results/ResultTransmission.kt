package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource

internal class ResultTransmission(
    configuration: SplitTradingConfiguration,
    private val source: MatchingResultSource,
    private val limits: MatchingResultDeliveryLimits,
    private val transport: MatchingResultDeliveryTransport,
    private val streams: List<SettlementStream>,
) {
    private val resultByteBudget = limits.maxInFlightBytes - limits.controlReserve(configuration)
    private val flights = linkedMapOf<Long, ResultFlight>()
    private var resultBytes = 0L
    var inFlightEntries = 0
        private set
    private val batches = ResultBatchEncoder(configuration, transport)
    private var prepared: PreparedResultBatch? = null
    val hasPreparedBatch: Boolean get() = prepared != null
    val hasFlights: Boolean get() = flights.isNotEmpty()

    operator fun get(correlation: Long): ResultFlight? = flights[correlation]

    fun timedOut(now: Long): Boolean =
        flights.values.any { now - it.sentAt >= limits.attemptTimeoutNs } ||
            prepared?.let { now - it.frame.createdAt >= limits.attemptTimeoutNs } == true

    fun sendResults(
        now: Long,
        generation: Long?,
    ): Int {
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
            recordSent(item, now)
        }
        return work
    }

    private fun recordSent(
        item: PreparedResultBatch,
        now: Long,
    ) {
        val stream = item.stream
        val first = stream.batch[stream.batchIndex].resultSequence
        val last = stream.batch[stream.batchIndex + item.entryCount - 1].resultSequence
        flights[item.frame.correlation] = ResultFlight(stream, first, last, stream.epoch, item.frame.bytes.size, now)
        inFlightEntries += item.entryCount
        stream.advanceBatch(item.entryCount)
        prepared = null
    }

    fun releaseThrough(
        stream: SettlementStream,
        through: Long,
    ) {
        val iterator = flights.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.stream === stream && entry.value.lastSequence <= through) {
                resultBytes -= entry.value.bytes
                inFlightEntries -= entry.value.entryCount
                iterator.remove()
            }
        }
    }

    fun discardPrepared(stream: SettlementStream) {
        if (prepared?.stream === stream) {
            resultBytes -= checkNotNull(prepared).frame.bytes.size
            prepared = null
        }
    }

    fun clear() {
        flights.clear()
        inFlightEntries = 0
        resultBytes = 0
    }
}
