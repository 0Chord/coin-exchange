package com.exchange.core.api.ledger.stream.application.port

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionRecord
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch

const val MAX_LEDGER_PAGE_ENTRIES = 32

interface FundsLedgerIngestionStore {
    /** 비어 있는 원장으로 시작할 수 있을 때만 null을 반환한다. */
    fun readPosition(): LedgerIngestionPosition?

    /** 전환 모드에서는 기존 원장에 아직 Kafka 위치가 없을 수 있다. */
    fun readCutoverPosition(): LedgerIngestionPosition?

    /** 기존 원장과 Kafka의 연속 분개가 일치하면 쓰기 권한과 재개 위치를 함께 확정한다. */
    fun handoff(
        position: LedgerIngestionPosition,
        prefixDigest: String,
    ): LedgerIngestionPosition

    /** 분개와 다음 Kafka 읽기 위치가 함께 커밋된 뒤 위치를 반환한다. */
    fun append(
        expected: LedgerIngestionPosition?,
        source: LedgerIngestionSource,
        offset: Long,
        batch: FundsLedgerBatch,
    ): LedgerIngestionPosition = appendPage(expected, source, listOf(LedgerIngestionRecord(offset, batch)))

    /** 연속된 분개와 페이지 마지막 오프셋의 다음 위치를 함께 커밋한다. */
    fun appendPage(
        expected: LedgerIngestionPosition?,
        source: LedgerIngestionSource,
        records: List<LedgerIngestionRecord>,
    ): LedgerIngestionPosition
}
