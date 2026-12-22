package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ENTRY_OVERHEAD_BYTES
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.METADATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.SNAPSHOT_WRITTEN_BYTES
import org.rocksdb.RocksDB
import org.rocksdb.WriteOptions
import java.nio.ByteBuffer
import java.util.Arrays

internal class HistorySnapshotRestore(
    private val database: RocksDB,
    private val writeOptions: WriteOptions,
    private val limits: TradingHistoryStorageLimits,
    private val knownKeys: TradingHistoryKeyFilter,
    private val validator: HistorySnapshotValidator,
) {
    private var restoredPreviousKey: ByteArray? = null
    private var restoredOrdinal: Long? = null
    private var restoredWrittenBytes: Long? = null
    private var restoredEntryBytes = 0L
    var maximumAdmissionSequence = 0L
        private set

    fun restore(
        key: ByteArray,
        value: ByteArray,
    ) {
        check(key.isNotEmpty() && key.size <= limits.maximumValueBytes) { "invalid history snapshot key length" }
        check(value.isNotEmpty() && value.size <= limits.maximumValueBytes) { "invalid history snapshot value length" }
        restoredPreviousKey?.let { check(Arrays.compareUnsigned(it, key) < 0) { "history snapshot keys are not strictly ordered" } }
        validator.validateSnapshotKey(key, value)
        if (key[0] == SNAPSHOT_WRITTEN_BYTES) {
            restoredWrittenBytes = ByteBuffer.wrap(value).long.also { check(it >= 0) { "invalid history snapshot write budget" } }
        } else {
            val bytes = Math.addExact(key.size.toLong() + value.size, ENTRY_OVERHEAD_BYTES)
            restoredEntryBytes = Math.addExact(restoredEntryBytes, bytes)
            check(restoredEntryBytes <= limits.maximumWrittenBytes) { "history snapshot exceeds the write byte limit" }
            database.put(writeOptions, key, value)
            knownKeys.add(key)
            if (key[0] == METADATA) {
                restoredOrdinal = ByteBuffer.wrap(value).long.also { check(it > 0) { "invalid history snapshot ordinal" } }
            }
        }
        restoredPreviousKey = key.copyOf()
    }

    fun finish(expectedOrdinal: Long): Long {
        check(expectedOrdinal >= 0 && (restoredOrdinal ?: 0L) == expectedOrdinal) { "history snapshot ordinal mismatch" }
        val written = checkNotNull(restoredWrittenBytes) { "history snapshot write budget is missing" }
        check(written in restoredEntryBytes..limits.maximumWrittenBytes) { "history snapshot write budget mismatch" }
        check(expectedOrdinal != 0L || (restoredEntryBytes == 0L && written == 0L)) { "empty history snapshot contains data" }
        var restoredMaximumAdmissionSequence = 0L
        database.newIterator().use { cursor ->
            cursor.seekToFirst()
            while (cursor.isValid) {
                cursor.status()
                val key = cursor.key()
                validator.validateSnapshotRow(key, cursor.value(), expectedOrdinal)
                if (key[0] == ADMISSION_DATA) {
                    restoredMaximumAdmissionSequence =
                        maxOf(restoredMaximumAdmissionSequence, ByteBuffer.wrap(key, 1, Long.SIZE_BYTES).long)
                }
                cursor.next()
            }
            cursor.status()
        }
        maximumAdmissionSequence = restoredMaximumAdmissionSequence
        return written
    }
}
