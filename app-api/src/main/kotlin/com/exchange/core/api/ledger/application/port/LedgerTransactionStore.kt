package com.exchange.core.api.ledger.application.port

import com.exchange.core.ledger.transaction.LedgerTransaction

/** 원장 거래는 추가만 허용하며 잔고는 호출자가 별도로 변경한다. */
interface LedgerTransactionStore {
    /** 거래와 분개 전체를 함께 저장하고 거래 ID나 원본 이벤트 ID가 중복되면 거절한다. */
    fun append(transaction: LedgerTransaction)

    /** 거래가 없을 때만 null을 반환한다. 분개가 누락되거나 손상된 거래는 오류로 처리한다. */
    fun findBySourceEventId(sourceEventId: String): LedgerTransaction?
}
