package com.exchange.core.api.trading.infrastructure.history.storage

import java.util.concurrent.TimeUnit

/** 접수 위치와 저장 위치는 같은 monitor에서 이동하고, RocksDB 쓰기는 잠금을 풀고 실행한다. */
internal class HistoryBatchWriter(
    private val storage: HistoryDatabase,
    private val limits: TradingHistoryStorageLimits,
    private val writes: PendingHistoryWrites,
    private val onFatal: (Throwable) -> Unit,
) : Runnable {
    private val signal = Object()
    val monitor: Any get() = signal
    var appendedOrdinal = 0L
        private set
    var appendedBytes = 0L
        private set
    var committedOrdinal = 0L
        private set
    var closed = false
        private set
    private var failure: Throwable? = null
    private var stopping = false
    private var flushRequested = false

    inline fun enqueue(
        transition: HistoryWrite,
        index: () -> Unit,
    ) {
        check(transition.ordinal == Math.addExact(appendedOrdinal, 1L)) { "history ordinals must be contiguous" }
        check(transition.bytes <= limits.maximumWrittenBytes - appendedBytes) { "trading history cumulative write byte limit exceeded" }
        awaitCapacity(transition.bytes)
        writes.enqueue(transition)
        index()
        markAppended(transition)
    }

    private fun markAppended(transition: HistoryWrite) {
        appendedOrdinal = transition.ordinal
        appendedBytes += transition.bytes
        signal.notifyAll()
    }

    private fun awaitCapacity(bytes: Long) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (!writes.hasRoom(bytes)) {
            flushRequested = true
            signal.notifyAll()
            awaitProgress(deadline)
        }
    }

    fun requireEmpty() {
        check(appendedOrdinal == 0L && committedOrdinal == 0L && writes.isEmpty) {
            "history snapshot requires an empty store"
        }
    }

    fun requireDrained() {
        check(writes.isEmpty)
    }

    fun restore(
        ordinal: Long,
        writtenBytes: Long,
    ) {
        appendedBytes = writtenBytes
        appendedOrdinal = ordinal
        committedOrdinal = ordinal
    }

    fun awaitDurableLocked(ordinal: Long): Long {
        if (committedOrdinal < ordinal) {
            val deadline = System.nanoTime() + WAIT_NANOS
            flushRequested = true
            signal.notifyAll()
            while (committedOrdinal < ordinal) awaitProgress(deadline)
        }
        return committedOrdinal
    }

    override fun run() {
        try {
            while (true) {
                val group = synchronized(monitor) { nextWriteGroup() } ?: return
                storage.write(group)
                synchronized(monitor) {
                    writes.committed(group)
                    committedOrdinal = group.last().ordinal
                    signal.notifyAll()
                }
            }
        } catch (error: Throwable) {
            recordFailure(error)
        }
    }

    private fun nextWriteGroup(): List<HistoryWrite>? {
        while (!writes.hasQueuedWrites && !stopping && failure == null) signal.wait()
        if (failure != null || (stopping && !writes.hasQueuedWrites)) return null
        val groupDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1)
        while (!flushRequested && !stopping && failure == null && writes.canGrowGroup()) {
            val remaining = groupDeadline - System.nanoTime()
            if (remaining <= 0) break
            TimeUnit.NANOSECONDS.timedWait(monitor, remaining)
        }
        if (failure != null) return null
        flushRequested = false
        return writes.takeGroup()
    }

    private fun awaitProgress(deadline: Long) {
        checkUsable()
        val remaining = deadline - System.nanoTime()
        check(remaining > 0) { "trading history writer did not make progress within 30 seconds" }
        TimeUnit.NANOSECONDS.timedWait(monitor, remaining)
        checkUsable()
    }

    fun checkUsable() {
        failure?.let { throw IllegalStateException("trading history store has failed", it) }
        check(!closed && !stopping) { "trading history store is closed" }
    }

    fun recordFailure(error: Throwable) {
        val first =
            synchronized(monitor) {
                val firstFailure = failure == null
                if (firstFailure) failure = error
                signal.notifyAll()
                firstFailure
            }
        if (first) {
            try {
                onFatal(error)
            } catch (notification: Throwable) {
                if (notification !== error) error.addSuppressed(notification)
            }
        }
    }

    fun stopAndJoin(writer: Thread): Boolean {
        var interrupted = false
        synchronized(monitor) {
            stopping = true
            signal.notifyAll()
        }
        val deadline = System.nanoTime() + WAIT_NANOS
        while (writer.isAlive) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            try {
                TimeUnit.NANOSECONDS.timedJoin(writer, remaining)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        return interrupted
    }

    fun markClosed() {
        closed = true
        writes.clear()
    }

    private companion object {
        val WAIT_NANOS = TimeUnit.SECONDS.toNanos(30)
    }
}
