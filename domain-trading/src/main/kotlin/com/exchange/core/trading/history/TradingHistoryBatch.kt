package com.exchange.core.trading.history

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.reservation.OrderReservation

/** 완전한 업무 전이 하나다. 거절한 요청에도 별도 순번을 부여한다. */
data class TradingHistoryBatch(
    val ordinal: Long,
    val request: AdmissionRequestRecord? = null,
    val admission: AdmissionRecord? = null,
    val completion: TradingCompletion? = null,
    val preparation: BalancePreparationRecord? = null,
    val reservations: List<OrderReservation> = emptyList(),
    val ledgerTransactions: List<LedgerTransaction> = emptyList(),
)
