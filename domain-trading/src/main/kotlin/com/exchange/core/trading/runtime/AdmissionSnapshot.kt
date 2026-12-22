package com.exchange.core.trading.runtime

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord

@ConsistentCopyVisibility
data class AdmissionSnapshot internal constructor(
    val balances: List<Balance>,
    val pendingOrders: List<AdmissionRecord>,
    val lastSequence: Long,
    val requests: List<AdmissionRequestRecord> = emptyList(),
    val preparations: List<BalancePreparationRecord> = emptyList(),
)
