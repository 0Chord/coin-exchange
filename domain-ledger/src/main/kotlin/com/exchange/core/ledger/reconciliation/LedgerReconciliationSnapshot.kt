package com.exchange.core.ledger.reconciliation

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerTransaction

/** 같은 DB 시점에서 완전히 읽은 자료. 읽을 수 있지만 손상된 기록은 문제 목록에 보존한다. */
class LedgerReconciliationSnapshot(
    transactions: List<LedgerTransaction>,
    balances: List<Balance>,
    reservations: List<ReservationHold>,
    problems: List<ReconciliationDifference> = emptyList(),
) {
    val transactions: List<LedgerTransaction> = java.util.List.copyOf(transactions)
    val balances: List<Balance> = java.util.List.copyOf(balances)
    val reservations: List<ReservationHold> = java.util.List.copyOf(reservations)
    val problems: List<ReconciliationDifference> = java.util.List.copyOf(problems)
}
