package com.exchange.core.api.ledger.application.port

import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.LedgerReconciliationSnapshot

/** 같은 DB 시점의 기록을 읽는다. 중간 실패 시 부분 결과를 반환하지 않는다. */
interface LedgerReconciliationStore {
    fun read(scope: LedgerReconciliationScope): LedgerReconciliationSnapshot
}
