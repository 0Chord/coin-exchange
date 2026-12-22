package com.exchange.core.api.trading.infrastructure.history.storage

import java.util.ArrayDeque

/** 큐에서 꺼내 DB에 쓰는 동안에도 전체 대기 한도와 미저장 조회에는 그 묶음을 포함한다. */
internal class PendingHistoryWrites(
    private val limits: TradingHistoryStorageLimits,
) {
    private val queue = ArrayDeque<HistoryWrite>()
    private val pendingValues = HashMap<HistoryKey, HistoryPut>()
    private var queuedEncodedBytes = 0L
    var pendingBytes = 0L
        private set
    var pendingCount = 0
        private set

    val hasQueuedWrites: Boolean get() = queue.isNotEmpty()
    val isEmpty: Boolean get() = pendingCount == 0 && queue.isEmpty() && pendingValues.isEmpty()

    fun hasRoom(bytes: Long): Boolean = pendingCount < limits.maximumPendingBatches && bytes <= limits.maximumPendingBytes - pendingBytes

    fun canGrowGroup(): Boolean = queue.size < limits.maximumGroupBatches && queuedEncodedBytes < limits.targetGroupBytes

    operator fun get(key: HistoryKey): ByteArray? = pendingValues[key]?.value

    fun enqueue(write: HistoryWrite) {
        queue.addLast(write)
        queuedEncodedBytes += write.bytes
        for (put in write.puts) pendingValues[put.key] = put
        pendingBytes += write.bytes
        pendingCount++
    }

    fun takeGroup(): List<HistoryWrite> {
        val selected = ArrayList<HistoryWrite>()
        var bytes = 0L
        while (queue.isNotEmpty() && selected.size < limits.maximumGroupBatches) {
            if (selected.isNotEmpty() && bytes + queue.first.bytes > limits.targetGroupBytes) break
            val pending = queue.removeFirst()
            selected.add(pending)
            bytes += pending.bytes
            queuedEncodedBytes -= pending.bytes
        }
        return selected
    }

    fun committed(group: List<HistoryWrite>) {
        for (pending in group) {
            for (put in pending.puts) pendingValues.remove(put.key, put)
            pendingBytes -= pending.bytes
            pendingCount--
        }
    }

    fun clear() {
        pendingValues.clear()
        queue.clear()
        queuedEncodedBytes = 0
        pendingBytes = 0
        pendingCount = 0
    }
}
