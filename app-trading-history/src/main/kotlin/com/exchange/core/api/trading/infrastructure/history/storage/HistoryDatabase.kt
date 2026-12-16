package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.METADATA
import org.rocksdb.BlockBasedTableConfig
import org.rocksdb.BloomFilter
import org.rocksdb.LRUCache
import org.rocksdb.Options
import org.rocksdb.RocksDB
import org.rocksdb.WriteBatch
import org.rocksdb.WriteBufferManager
import org.rocksdb.WriteOptions
import java.nio.file.Files
import java.nio.file.Path

internal class HistoryDatabase private constructor(
    val database: RocksDB,
    val writeOptions: WriteOptions,
    private val options: Options,
    private val buffers: WriteBufferManager,
    private val cache: LRUCache,
    private val filter: BloomFilter,
) {
    fun forEachEntry(accept: (ByteArray, ByteArray) -> Unit) {
        database.newIterator().use { cursor ->
            cursor.seekToFirst()
            while (cursor.isValid) {
                cursor.status()
                accept(cursor.key(), cursor.value())
                cursor.next()
            }
            cursor.status()
        }
    }

    fun nextEntry(
        prefix: Byte,
        previous: ByteArray?,
    ): Pair<ByteArray, ByteArray>? =
        database.newIterator().use { cursor ->
            if (previous == null) {
                cursor.seek(byteArrayOf(prefix))
            } else {
                cursor.seek(previous)
                if (cursor.isValid && cursor.key().contentEquals(previous)) cursor.next()
            }
            cursor.status()
            if (!cursor.isValid) return@use null
            val key = cursor.key()
            if (key.isEmpty() || key[0] != prefix) null else key to cursor.value()
        }

    fun write(group: List<HistoryWrite>) {
        WriteBatch().use { write ->
            val last = group.last()
            group.forEach { pending ->
                pending.puts.forEach { put ->
                    if (put.key.bytes[0] != METADATA || pending === last) write.put(put.key.bytes, put.value)
                }
            }
            database.write(writeOptions, write)
        }
    }

    fun closeAfter(failure: Throwable?): Throwable? {
        var closeFailure = failure
        for (resource in listOf(database, writeOptions, options, buffers, cache, filter)) {
            try {
                resource.close()
            } catch (error: Throwable) {
                if (closeFailure == null) closeFailure = error else closeFailure.addSuppressed(error)
            }
        }
        return closeFailure
    }

    companion object {
        /** 파생 이력은 새 경로에서 시작한다. 샤드마다 256 KiB를 예약하므로 제한된 캐시를 한 샤드로 운영한다. */
        fun <T> open(
            directory: Path,
            limits: TradingHistoryStorageLimits,
            rebuildable: Boolean,
            create: (HistoryDatabase) -> T,
        ): T {
            RocksDB.loadLibrary()
            Files.createDirectory(directory)
            val resources = ArrayList<AutoCloseable>()
            try {
                val cache = LRUCache(limits.cacheBytes, 0, true).also(resources::add)
                val buffers = WriteBufferManager(limits.writeBufferBytes, cache, true).also(resources::add)
                val filter = BloomFilter(10.0).also(resources::add)
                val table =
                    BlockBasedTableConfig()
                        .setBlockCache(cache)
                        .setCacheIndexAndFilterBlocks(true)
                        .setCacheIndexAndFilterBlocksWithHighPriority(true)
                        .setPinL0FilterAndIndexBlocksInCache(false)
                        .setPinTopLevelIndexAndFilter(false)
                        .setFilterPolicy(filter)
                val options =
                    Options()
                        .setCreateIfMissing(true)
                        .setErrorIfExists(true)
                        .setWriteBufferSize(limits.writeBufferBytes / 2)
                        .setMaxWriteBufferNumber(2)
                        .setWriteBufferManager(buffers)
                        .setMaxOpenFiles(limits.maximumOpenFiles)
                        .setMaxBackgroundJobs(2)
                        .setMaxTotalWalSize(limits.writeBufferBytes * 2)
                        .setTableFormatConfig(table)
                        .also(resources::add)
                val writes = WriteOptions().setSync(!rebuildable).setDisableWAL(rebuildable).also(resources::add)
                val database = RocksDB.open(options, directory.toString()).also(resources::add)
                return create(HistoryDatabase(database, writes, options, buffers, cache, filter))
            } catch (error: Throwable) {
                resources.asReversed().forEach {
                    try {
                        it.close()
                    } catch (closing: Throwable) {
                        error.addSuppressed(closing)
                    }
                }
                throw error
            }
        }
    }
}
