package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

/** Diagnostic run only: all timing is node-local, and no financial state is inspected or changed. */
internal class ComparisonSettlementProbe {
    private class Timing {
        val count = AtomicLong()
        val total = AtomicLong()
        val max = AtomicLong()
        private val bins = AtomicLongArray(64)

        fun record(ns: Long) {
            val value = maxOf(0, ns)
            count.incrementAndGet()
            total.addAndGet(value)
            max.accumulateAndGet(value, ::maxOf)
            bins.incrementAndGet(if (value == 0L) 0 else 64 - java.lang.Long.numberOfLeadingZeros(value))
        }

        fun snapshot(): Map<String, Any> =
            mapOf(
                "count" to count.get(),
                "totalNs" to total.get(),
                "maxNs" to max.get(),
                "powerOfTwoUpperBoundNsBins" to (0 until bins.length()).map { bins.get(it) },
            )
    }

    private data class Flight(
        val sentAt: Long,
        val count: Int,
        val through: Long,
        var fundsReplyAt: Long = 0,
        var ackOffered: Boolean = false,
    )

    private val reads = Timing()
    private val readObservation = Timing()
    private val metadataReads = Timing()
    private val resultReplies = Timing()
    private val ackReplies = Timing()
    private val fundsReplyToAckOffer = Timing()
    private val creditRoundTrip = Timing()
    private val pollGaps = Timing()
    private val frames = AtomicLong()
    private val entries = AtomicLong()
    private val acceptedBytes = AtomicLong()
    private val failures = AtomicLong()
    private val connectionAttempts = AtomicLong()
    private val replyCodes = ConcurrentHashMap<String, AtomicLong>()
    private val occupancyNs = AtomicLongArray(1025)
    private val configuredWindow = AtomicLong()
    private val occupancy = AtomicLong()
    private val occupancyAt = AtomicLong(System.nanoTime())
    private val awaitingMatchingAck = AtomicLong()
    private val flights = linkedMapOf<Long, Flight>() // Delivery thread alone owns connection state.

    fun agent(
        settings: SplitTradingNodeSettings,
        source: MatchingResultSource,
    ): MatchingResultDeliveryAgent {
        configuredWindow.set(
            settings.configuration.resultDeliveryLimits.maxInFlightEntries
                .toLong(),
        )
        var agent: MatchingResultDeliveryAgent? = null
        val observed =
            object : MatchingResultSource by source {
                override fun readResults(
                    generation: Long,
                    stream: MatchingResultStream,
                    fromSequence: Long,
                    maxEntries: Int,
                    maxBytes: Long,
                ): CompletableFuture<MatchingResultRead> {
                    val started = System.nanoTime()
                    val metadata = maxBytes == 1L
                    val measured =
                        object : CompletableFuture<MatchingResultRead>() {
                            @Volatile var readyAt = 0L

                            override fun join(): MatchingResultRead {
                                val value = super.join()
                                readObservation.record(System.nanoTime() - readyAt)
                                return value
                            }
                        }
                    source.readResults(generation, stream, fromSequence, maxEntries, maxBytes).whenComplete { value, error ->
                        measured.readyAt = System.nanoTime()
                        (if (metadata) metadataReads else reads).record(measured.readyAt - started)
                        if (error == null) measured.complete(value) else measured.completeExceptionally(error)
                    }
                    return measured
                }
            }
        val factory =
            SplitResultDeliveryConnectionFactory { endpoint, timeout, onReply ->
                connectionAttempts.incrementAndGet()
                val ackSent = mutableMapOf<Long, Long>()
                val attempt =
                    AeronSplitResultDeliveryConnectionFactory.begin(endpoint, timeout) { reply ->
                        val now = System.nanoTime()
                        replyCodes.computeIfAbsent("${reply.role}:${reply.code}") { AtomicLong() }.incrementAndGet()
                        val flight = flights[reply.correlationId]
                        if (flight != null) {
                            resultReplies.record(now - flight.sentAt)
                            flight.fundsReplyAt = now
                        }
                        ackSent.remove(reply.correlationId)?.let { ackReplies.record(now - it) }
                        val ack = reply.ack
                        if (reply.role == TradingServiceRole.MATCHING && ack != null) {
                            val completed = flights.filterValues { it.through <= ack.through }
                            completed.forEach { (id, sent) ->
                                creditRoundTrip.record(now - sent.sentAt)
                                flights.remove(id)
                            }
                            awaitingMatchingAck.set(flights.values.sumOf { it.count }.toLong())
                        }
                        onReply(reply)
                    }
                object : SplitResultDeliveryConnectAttempt {
                    override fun poll(): SplitResultDeliveryConnection? {
                        val connection = attempt.poll() ?: return null
                        return object : SplitResultDeliveryConnection by connection {
                            private var previousPoll = 0L

                            override fun poll(): Int {
                                val now = System.nanoTime()
                                if (previousPoll != 0L) pollGaps.record(now - previousPoll)
                                previousPoll = now
                                return connection.poll()
                            }

                            override fun offer(bytes: ByteArray): Long {
                                val accepted = connection.offer(bytes)
                                if (accepted <= 0) {
                                    failures.incrementAndGet()
                                    return accepted
                                }
                                val now = System.nanoTime()
                                // Parse only the wire object, without reconstructing domain event graphs.
                                val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                                val flags = header.getShort(6).toInt() and 65_535
                                val bodyOffset = SplitResultDeliveryCodec.HEADER_BYTES
                                val wire =
                                    if (flags == 0) {
                                        SplitResultCommand.parser().parseFrom(bytes, bodyOffset, bytes.size - bodyOffset)
                                    } else {
                                        require(flags == 3)
                                        val expandedLength = header.getInt(bodyOffset)
                                        require(expandedLength in 1..SplitResultDeliveryCodec.MAX_BODY_BYTES)
                                        val expanded = ByteArray(expandedLength)
                                        SplitBatchCompression.decompress(
                                            bytes,
                                            bodyOffset + Int.SIZE_BYTES,
                                            bytes.size - bodyOffset - Int.SIZE_BYTES,
                                            expanded,
                                            0,
                                            expandedLength,
                                        )
                                        SplitResultCommand.parser().parseFrom(expanded)
                                    }
                                val results =
                                    when (wire.bodyCase) {
                                        SplitResultCommand.BodyCase.APPLY -> listOf(wire.apply)
                                        SplitResultCommand.BodyCase.APPLY_BATCH -> wire.applyBatch.resultsList
                                        else -> emptyList()
                                    }
                                if (results.isNotEmpty()) {
                                    frames.incrementAndGet()
                                    entries.addAndGet(results.size.toLong())
                                    acceptedBytes.addAndGet(bytes.size.toLong())
                                    flights[wire.correlationId] = Flight(now, results.size, results.last().resultSequence)
                                    awaitingMatchingAck.set(flights.values.sumOf { it.count }.toLong())
                                } else if (wire.bodyCase == SplitResultCommand.BodyCase.RECORD_ACK) {
                                    ackSent[wire.correlationId] = now
                                    flights.values
                                        .filter { it.through <= wire.recordAck.through && it.fundsReplyAt != 0L && !it.ackOffered }
                                        .forEach {
                                            fundsReplyToAckOffer.record(now - it.fundsReplyAt)
                                            it.ackOffered = true
                                        }
                                }
                                return accepted
                            }
                        }
                    }

                    override fun close() = attempt.close()
                }
            }
        return MatchingResultDeliveryAgent(
            settings.configuration,
            observed,
            settings.endpoint(false),
            settings.endpoint(true),
            connectionFactory = factory,
            nanoTime = {
                System.nanoTime().also { now -> agent?.let { updateOccupancy(now, SplitServiceInspection.inFlightEntries(it)) } }
            },
        ).also { agent = it }
    }

    private fun updateOccupancy(
        now: Long,
        current: Int,
    ) {
        val previousAt = occupancyAt.getAndSet(now)
        occupancyNs.addAndGet(occupancy.get().toInt().coerceIn(0, occupancyNs.length() - 1), maxOf(0, now - previousAt))
        occupancy.set(current.toLong())
    }

    fun snapshot(): Map<String, Any> {
        val duration = (0..configuredWindow.get().toInt()).map { occupancyNs.get(it) }.toMutableList()
        duration[occupancy.get().toInt().coerceIn(0, occupancyNs.length() - 1)] += maxOf(0, System.nanoTime() - occupancyAt.get())
        return mapOf(
            "scope" to
                "cumulative test-only diagnostic; wire parse/decompression overhead; local monotonic time; single market; window sampled at existing agent clock calls; use checkpoint deltas",
            "acceptedFrames" to frames.get(),
            "acceptedEntries" to entries.get(),
            "acceptedBytes" to acceptedBytes.get(),
            "failedOffers" to failures.get(),
            "connectionAttempts" to connectionAttempts.get(),
            "replyCodes" to replyCodes.mapValues { it.value.get() },
            "entriesAwaitingMatchingAck" to awaitingMatchingAck.get(),
            "agentInFlightEntries" to occupancy.get(),
            "agentEntryOccupancyNs" to duration,
            "ownerReadRequestToCompletion" to reads.snapshot(),
            "metadataReadRequestToCompletion" to metadataReads.snapshot(),
            "ownerReadCompletionToAgentJoin" to readObservation.snapshot(),
            "acceptedResultToFundsReply" to resultReplies.snapshot(),
            "fundsReplyToAckOffer" to fundsReplyToAckOffer.snapshot(),
            "ackOfferToMatchingReply" to ackReplies.snapshot(),
            "resultOfferToMatchingDurableAck" to creditRoundTrip.snapshot(),
            "connectionPollGap" to pollGaps.snapshot(),
        )
    }
}
