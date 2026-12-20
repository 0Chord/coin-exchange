package com.exchange.core.api.trading.application.model.feed

import com.exchange.core.ledger.reconciliation.ReconciliationDifference

/** 복구 당시의 판정과 그 근거가 된 자금 위치다. */
data class OrderQueryRecoveryVerdict(
    val status: OrderQueryRecoveryStatus,
    val reason: OrderQueryRecoveryFailure? = null,
    val logPosition: Long? = null,
    val ledgerThrough: Long? = null,
    val differences: List<ReconciliationDifference> = emptyList(),
)
