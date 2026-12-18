package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.trading.protocol.result.MatchingResultStream

internal class ResultReadQueue(
    private val source: MatchingResultSource,
    private val limits: MatchingResultDeliveryLimits,
    private val streams: List<SettlementStream>,
    private val canSend: (MatchingResultStream) -> Boolean,
) {
    var pending: PendingResultRead? = null
        private set
    private var nextStream = 0

    fun cancel(stream: SettlementStream) {
        if (pending?.stream !== stream) return
        pending?.result?.cancel(false)
        pending = null
    }

    fun takeCompleted(): PendingResultRead? {
        val request = pending ?: return null
        if (!request.result.isDone) return null
        pending = null
        return request
    }

    /** 오래된 조회보다 앞선 누적 ACK는 실제 발급 순번을 재확인한 뒤 기록한다. */
    fun refreshResultIssuance(
        now: Long,
        generation: Long?,
    ): Int {
        if (pending != null) return 0
        val stream = streams.firstOrNull { it.failure == null && it.needsIssuedRefresh } ?: return 0
        val future = source.readResults(checkNotNull(generation), stream.identity, 1, 1, 1)
        pending = PendingResultRead(stream, stream.epoch, 1, now, checkNotNull(stream.pendingAck).through, future)
        return 1
    }

    /** 전송 중인 묶음을 늘리기 전에 앞선 ACK의 발급 순번 검증과 현재 보관 한도를 확인한다. */
    fun readNextResults(
        now: Long,
        generation: Long?,
        hasPreparedBatch: Boolean,
        inFlightEntries: Int,
    ): Int {
        val metadataWork = refreshResultIssuance(now, generation)
        if (pending != null) return metadataWork
        if (hasPreparedBatch || streams.any { it.batchIndex < it.batch.size } || inFlightEntries >= limits.maxInFlightEntries) return 0
        repeat(streams.size) {
            val stream = streams[nextStream]
            nextStream = (nextStream + 1) % streams.size
            val cursor = stream.cursor
            if (stream.failure != null || cursor == null || stream.needsProgress || !canSend(stream.identity)) return@repeat
            val active = checkNotNull(generation)
            val waiting = stream.retryAt?.let { now - it < 0 } == true
            if (!waiting || (stream.emptyTailCursor == cursor && source.hasResultAt(active, stream.identity, cursor))) {
                stream.emptyTailCursor = null
                val future = source.readResults(active, stream.identity, cursor, limits.maxReadEntries, limits.maxReadBytes)
                pending = PendingResultRead(stream, stream.epoch, cursor, now, null, future)
                return 1
            }
        }
        return 0
    }
}
