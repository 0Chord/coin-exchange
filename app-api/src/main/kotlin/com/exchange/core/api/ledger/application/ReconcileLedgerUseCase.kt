package com.exchange.core.api.ledger.application

import com.exchange.core.api.ledger.application.port.LedgerReconciliationStore
import com.exchange.core.api.ledger.application.port.LedgerReconciliationUnavailableException
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReconciliationStatus

/** 읽기가 모두 끝난 뒤 비교한다. 조회 실패는 불일치나 빈 대상과 구분한다. */
class ReconcileLedgerUseCase(
    private val store: LedgerReconciliationStore,
) {
    fun reconcile(scope: LedgerReconciliationScope): LedgerReconciliationReport =
        try {
            LedgerReconciliation().compare(scope, store.read(scope))
        } catch (failure: LedgerReconciliationUnavailableException) {
            LedgerReconciliationReport(scope, ReconciliationStatus.UNAVAILABLE, failure = failure.failure, detail = failure.message)
        }
}
