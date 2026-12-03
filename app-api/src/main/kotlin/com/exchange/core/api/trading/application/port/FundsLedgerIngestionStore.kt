package com.exchange.core.api.trading.application.port

import com.exchange.core.trading.FundsLedgerBatch

internal interface FundsLedgerIngestionStore {
    /** 비어 있는 원장으로 시작할 수 있을 때만 null을 반환한다. */
    fun readPosition(): LedgerIngestionPosition?

    /** 분개와 다음 Kafka 읽기 위치가 함께 커밋된 뒤 위치를 반환한다. */
    fun append(
        expected: LedgerIngestionPosition?,
        source: LedgerIngestionSource,
        offset: Long,
        batch: FundsLedgerBatch,
    ): LedgerIngestionPosition
}

internal data class LedgerIngestionSource(
    val clusterId: String,
    val topic: String,
    val topicId: String,
    val partition: Int,
)

internal data class LedgerIngestionPosition(
    val source: LedgerIngestionSource,
    val nextOffset: Long,
    val ledgerThrough: Long,
)

internal class LedgerIngestionPositionChangedException : RuntimeException("Kafka 원장 저장 위치가 변경됐다")

internal class LedgerIngestionStoreUnavailableException(
    message: String,
    cause: Throwable,
) : RuntimeException(message, cause)
