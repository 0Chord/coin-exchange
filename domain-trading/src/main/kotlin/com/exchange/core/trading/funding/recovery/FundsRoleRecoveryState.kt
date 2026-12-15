package com.exchange.core.trading.funding.recovery

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.funding.state.FundsResultRecoveryState
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.query.QueryFactsRecovery
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import java.util.Collections

/** 자금 역할의 금융 상태와 아직 확인되지 않은 전달 책임을 함께 복원하는 불변 값이다. */
class FundsRoleRecoveryState(
    val configuration: FundsDispatchConfiguration,
    val financial: BoundedFundingRecoveryState,
    val dispatch: FundsDispatchSnapshot,
    assetTotals: Map<AssetId, Long>,
    val results: FundsResultRecoveryState? = null,
    approvalInputs: List<FundsOrderDispatch> = emptyList(),
    cancellations: List<FundsCancellationSnapshot> = emptyList(),
    val lastCancellationSequence: Long = 0L,
    val queryAdmissions: QueryFactsRecovery<FundsOrderDispatch>? = null,
    querySettlements: Map<MarketId, QueryFactsRecovery<SettlementFact>> = emptyMap(),
    val ledger: FundsLedgerRecovery? = null,
) {
    val assetTotals: Map<AssetId, Long> = Collections.unmodifiableMap(LinkedHashMap(assetTotals))
    val approvalInputs: List<FundsOrderDispatch> = java.util.List.copyOf(approvalInputs)
    val cancellations: List<FundsCancellationSnapshot> = java.util.List.copyOf(cancellations)
    val querySettlements: Map<MarketId, QueryFactsRecovery<SettlementFact>> = Collections.unmodifiableMap(LinkedHashMap(querySettlements))
}
