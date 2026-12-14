package com.exchange.core.trading.funding.state

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.settlement.ProvedSingleFillLedger

/** Archive 재생에서만 새로 적용된 금융 효과를 전달한다. */
interface FundsArchiveFacts {
    val capturesOrderQueryFacts: Boolean get() = true

    val defersSingleFillLedger: Boolean get() = false

    val reusesSettlementPostings: Boolean get() = false

    fun singleFillLedger(
        position: Long,
        fill: ProvedSingleFillLedger,
    ) {
        error("deferred ledger requires an explicit receiver")
    }

    fun admission(fact: FundsOrderDispatch)

    fun settlement(
        fact: SettlementFact,
        position: Long,
        transactions: List<LedgerTransaction>,
    )

    fun cancellation(input: FundsOrderDispatch) = Unit

    fun appliedResult(result: MatchingResultEnvelope) = Unit

    fun ledger(
        position: Long,
        transactions: List<LedgerTransaction>,
    )
}
