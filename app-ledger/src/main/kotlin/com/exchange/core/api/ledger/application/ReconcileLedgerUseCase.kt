package com.exchange.core.api.ledger.application

import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope

/** 읽기가 모두 끝난 뒤 비교한다. 조회 실패는 불일치나 빈 대상과 구분한다. */
interface ReconcileLedgerUseCase {
    fun reconcile(scope: LedgerReconciliationScope): LedgerReconciliationReport
}
