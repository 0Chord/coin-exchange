package com.exchange.core.api.ledger.application

import com.exchange.core.api.ledger.application.port.LedgerReconciliationStore
import com.exchange.core.api.ledger.application.port.LedgerReconciliationUnavailableException
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReconciliationStatus

class ReconcileLedgerUseCaseImpl(
    private val store: LedgerReconciliationStore,
) : ReconcileLedgerUseCase {
    override fun reconcile(scope: LedgerReconciliationScope): LedgerReconciliationReport =
        try {
            LedgerReconciliation().compare(scope, store.read(scope))
        } catch (failure: LedgerReconciliationUnavailableException) {
            LedgerReconciliationReport(scope, ReconciliationStatus.UNAVAILABLE, failure = failure.failure, detail = failure.message)
        }
}
