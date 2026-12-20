package com.exchange.core.api.trading.infrastructure.history.storage

import org.rocksdb.RocksDB

/** 대기 중인 overlay·네이티브 블록 캐시·memtable·table reader에 각각 한도를 적용한다. */
data class TradingHistoryStorageLimits(
    val cacheBytes: Long = 32L * 1_024 * 1_024,
    val writeBufferBytes: Long = 16L * 1_024 * 1_024,
    val maximumPendingBytes: Long = 64L * 1_024 * 1_024,
    val maximumPendingBatches: Int = 1_024,
    val maximumValueBytes: Int = 16 * 1_024 * 1_024,
    val maximumGroupBatches: Int = 256,
    val targetGroupBytes: Long = 256L * 1_024,
    val maximumOpenFiles: Int = 64,
    val maximumWrittenBytes: Long = 8L * 1_024 * 1_024 * 1_024,
    val maximumCachedAdmissionIndexes: Int = 16_384,
    val maximumCachedAdmissionIndexBytes: Long = 8L * 1_024 * 1_024,
) {
    init {
        // RocksDB 10.1.3은 고정 메모리 예약을 256 KiB 단위로 계산한다. 엄격한 한도를 적용한 캐시 하나에
        // memtable과 동시에 사용하는 table reader·filter 예약 공간도 남겨 둔다.
        require(cacheBytes >= 2L * 1_024 * 1_024) { "history cache must be at least 2 MiB" }
        require(writeBufferBytes >= 65_536 && writeBufferBytes <= cacheBytes / 2) {
            "history write buffers must fit within half of the strict cache"
        }
        require(maximumPendingBytes > 0 && maximumPendingBatches > 0)
        require(maximumValueBytes in 1_024..64 * 1_024 * 1_024)
        require(maximumGroupBatches in 1..maximumPendingBatches && targetGroupBytes > 0)
        require(maximumOpenFiles in 16..1_024)
        require(maximumWrittenBytes > 0)
        require(maximumCachedAdmissionIndexes >= 0 && maximumCachedAdmissionIndexBytes >= 0)
    }
}
