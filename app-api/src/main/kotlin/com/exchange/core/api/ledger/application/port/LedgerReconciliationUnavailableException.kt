package com.exchange.core.api.ledger.application.port

import com.exchange.core.ledger.reconciliation.ReconciliationFailure

class LedgerReconciliationUnavailableException(
    val failure: ReconciliationFailure,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
