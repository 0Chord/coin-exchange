package com.exchange.core.trading.runtime

import com.exchange.core.trading.history.TradingHistoryBatch

internal class AdmissionHistoryBuffer(
    private val limit: Int,
) {
    private val batches = ArrayDeque<TradingHistoryBatch>()
    var lastOrdinal = 0L
        private set
    var durableOrdinal = 0L
        private set
    val size: Int get() = batches.size
    val isFull: Boolean get() = batches.size >= limit
    val oldestOrdinal: Long get() = batches.first().ordinal

    init {
        require(limit > 0) { "history batch limit must be positive" }
    }

    fun stage(batch: TradingHistoryBatch) {
        lastOrdinal = batch.ordinal
        batches.addLast(batch)
    }

    inline fun drain(
        durable: Long,
        evict: (TradingHistoryBatch) -> Unit,
    ) {
        check(durable in durableOrdinal..lastOrdinal) { "invalid history durability acknowledgement" }
        durableOrdinal = durable
        while (batches.isNotEmpty() && batches.first().ordinal <= durable) {
            evict(batches.first())
            batches.removeFirst()
        }
    }

    fun requireDurable() {
        check(batches.isEmpty() && durableOrdinal == lastOrdinal) { "checkpoint history is not durable" }
    }

    fun isPristine(): Boolean = lastOrdinal == 0L && batches.isEmpty()

    fun restore(ordinal: Long) {
        lastOrdinal = ordinal
        durableOrdinal = ordinal
    }
}
