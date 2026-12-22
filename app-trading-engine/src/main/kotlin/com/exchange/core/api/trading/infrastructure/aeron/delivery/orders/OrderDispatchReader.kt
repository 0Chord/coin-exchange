package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus

internal class OrderDispatchReader(
    private val source: FundsDispatchSource,
    private val limits: FundsOrderDeliveryLimits,
    private val streams: List<OrderDispatchStream>,
    private val transmission: OrderTransmission,
    private val failStream: (OrderDispatchStream, String) -> Unit,
) {
    private var read: PendingOrderRead? = null
    private var nextStream = 0

    fun timedOut(now: Long): Boolean = read?.let { now - it.createdAt >= limits.attemptTimeoutNs } == true

    fun consumeRead(
        now: Long,
        generation: Long?,
    ): Int {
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
        stream.confirm(result.matchingAppliedThrough)
        stream.issued = result.issued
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
                receiveBatch(request, result, now)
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

    private fun receiveBatch(
        request: PendingOrderRead,
        result: FundsDispatchRead,
        now: Long,
    ) {
        val stream = request.stream
        var expected: Long? = request.from
        var bytes = 0L
        for (input in result.entries) {
            if (input.stream != stream.identity || input.dispatchSequence != expected || input.dispatchSequence > stream.issued) {
                failStream(stream, "source dispatch batch is not a continuous configured stream")
                return
            }
            bytes = Math.addExact(bytes, input.dispatchCanonicalBytes)
            expected = after(input.dispatchSequence)
        }
        if (result.entries.size > request.maxEntries || bytes > limits.maxReadBytes ||
            result.nextSequence != expected
        ) {
            failStream(stream, "source dispatch read exceeded its bounds or cursor contract")
            return
        }
        stream.batch = result.entries
        stream.batchIndex = 0
        stream.batchNext = result.nextSequence
        stream.gapRecovery = false
        if (result.entries.isEmpty()) stream.retryAt = now + limits.busyMinDelayNs
    }

    fun scheduleRead(
        now: Long,
        generation: Long?,
    ): Int {
        if (read != null || !transmission.canRead || streams.any { it.batchIndex < it.batch.size }) return 0
        repeat(streams.size) {
            val stream = streams[nextStream]
            nextStream = (nextStream + 1) % streams.size
            val cursor = stream.cursor
            if (stream.probeThrough != null && transmission.hasFlight(stream)) return@repeat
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

    fun cancel(stream: OrderDispatchStream) {
        if (read?.stream === stream) {
            read?.result?.cancel(false)
            read = null
        }
    }

    private fun after(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
