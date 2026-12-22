package com.exchange.core.trading.runtime

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.result.MatchingCommandResult
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion

@ConsistentCopyVisibility
data class TradingSnapshot internal constructor(
    val balances: List<Balance>,
    val reservations: List<OrderReservation>,
    val pendingOrders: List<AdmissionRecord>,
    val completions: List<TradingCompletion>,
    val ledgerTransactions: List<LedgerTransaction>,
    val matchingResults: List<MatchingCommandResult>,
    val lastAdmissionSequence: Long,
    val requests: List<AdmissionRequestRecord>,
    val preparations: List<BalancePreparationRecord>,
)
