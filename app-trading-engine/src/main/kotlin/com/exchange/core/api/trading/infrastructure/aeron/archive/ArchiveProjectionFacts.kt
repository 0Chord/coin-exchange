package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

data class ArchiveProjectionFacts(
    val admissions: List<FundsOrderDispatch>,
    val matching: List<MatchingResultEnvelope>,
    val settlements: List<ArchiveSettlement>,
    val ledger: List<FundsLedgerBatch>,
    val cancellations: List<FundsOrderDispatch> = emptyList(),
    val appliedResults: List<MatchingResultEnvelope> = emptyList(),
)
