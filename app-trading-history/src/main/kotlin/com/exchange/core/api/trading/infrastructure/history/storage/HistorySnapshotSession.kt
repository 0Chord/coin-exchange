package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.SNAPSHOT_WRITTEN_BYTES
import org.rocksdb.WriteOptions
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class HistorySnapshotSession(
    private val storage: HistoryDatabase,
    private val limits: TradingHistoryStorageLimits,
    private val knownKeys: TradingHistoryKeyFilter,
    private val codec: TradingHistoryCodec,
    private val writing: HistoryBatchWriter,
) {
    private val snapshotLifecycle = ReentrantLock()
    private val monitor = writing.monitor
    private var snapshotOperation: Thread? = null
    private var restore: HistorySnapshotRestore? = null
    private val database = storage.database

    fun requireIdle() {
        check(snapshotOperation == null) { "history snapshot operation is in progress" }
    }

    fun export(accept: (ByteArray, ByteArray) -> Unit): Long =
        snapshotLifecycle.withLock {
            val ordinal =
                synchronized(monitor) {
                    writing.checkUsable()
                    requireIdle()
                    writing.awaitDurableLocked(writing.appendedOrdinal)
                    writing.requireDrained()
                    snapshotOperation = Thread.currentThread()
                    writing.committedOrdinal
                }
            try {
                storage.forEachEntry(accept)
                accept(byteArrayOf(SNAPSHOT_WRITTEN_BYTES), ByteBuffer.allocate(Long.SIZE_BYTES).putLong(writing.appendedBytes).array())
                ordinal
            } finally {
                synchronized(monitor) { snapshotOperation = null }
            }
        }

    fun beginRestore(writeOptions: WriteOptions) {
        writing.requireEmpty()
        database.newIterator().use { cursor ->
            cursor.seekToFirst()
            cursor.status()
            check(!cursor.isValid) { "history snapshot requires an empty database" }
        }
        snapshotOperation = Thread.currentThread()
        restore = HistorySnapshotRestore(database, writeOptions, limits, knownKeys, HistorySnapshotValidator(database, codec))
    }

    fun restoreEntry(
        key: ByteArray,
        value: ByteArray,
    ) {
        currentRestore().restore(key, value)
    }

    fun completeRestore(expectedOrdinal: Long): Long {
        val session = currentRestore()
        writing.restore(expectedOrdinal, session.finish(expectedOrdinal))
        snapshotOperation = null
        restore = null
        return session.maximumAdmissionSequence
    }

    private fun currentRestore(): HistorySnapshotRestore {
        writing.checkUsable()
        check(snapshotOperation === Thread.currentThread()) { "history snapshot restore is not owned by this thread" }
        return checkNotNull(restore) { "history snapshot restore is not owned by this thread" }
    }

    fun closeAfterExport(close: () -> Unit) {
        check(!snapshotLifecycle.isHeldByCurrentThread) { "cannot close trading history inside a snapshot callback" }
        snapshotLifecycle.withLock { close() }
    }
}
