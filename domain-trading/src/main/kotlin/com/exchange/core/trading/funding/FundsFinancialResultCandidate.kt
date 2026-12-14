package com.exchange.core.trading.funding

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.FundsResultReceipt
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.ProvedSingleFillLedger
import java.math.BigInteger

internal class FundsFinancialResultCandidate(
    val taker: BoundedLiveOrder,
    val participants: List<BoundedLiveOrder>,
    val settlement: OrderSettlementCandidate,
    val directSingleFill: Boolean,
    val nextFeeRevenue: BigInteger?,
    val receipt: FundsResultReceipt,
    val settlementFact: SettlementFact?,
    val ledgerBatch: FundsLedgerBatch?,
    val ledgerTransactions: List<LedgerTransaction>,
    val provedLedger: ProvedSingleFillLedger?,
)
