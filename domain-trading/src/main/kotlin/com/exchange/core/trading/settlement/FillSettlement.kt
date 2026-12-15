package com.exchange.core.trading.settlement

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.settlement.OrderFillSettlementPlan

data class FillSettlement(
    val execution: SettlementExecution,
    val makerPlan: OrderFillSettlementPlan,
    val takerPlan: OrderFillSettlementPlan,
    val transaction: LedgerTransaction,
)
