package com.exchange.core.trading.history.checkpoint

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.trading.policy.PolicySnapshot
import com.exchange.core.trading.request.execution.TradingIncident
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.TradingInboxSnapshot
import com.exchange.core.trading.request.inbox.immutableRequestInbox
import com.exchange.core.trading.request.topology.TradingClusterManifest
import java.math.BigInteger
import java.util.Collections

/** 통합 복구 값에서 주문장만 제외한 불변 금융 투영이다. 새 저장 형식은 아니다. */
class BoundedFundingRecoveryState(
    val manifest: TradingClusterManifest,
    val lifecycle: TradingLifecycle,
    balances: List<Balance>,
    feeRevenueByAsset: Map<AssetId, BigInteger>,
    usedBalances: List<TradingBalanceKey>,
    preparations: List<OpeningBalanceResult>,
    accounts: List<UserId>,
    liveOrders: List<TradingLiveOrderSnapshot>,
    markets: List<TradingMarketProgressSnapshot>,
    inbox: TradingInboxSnapshot,
    val lastAdmissionSequence: Long,
    val lastPreparationSequence: Long,
    val preparationCanonicalBytes: Long,
    val incident: TradingIncident? = null,
    val policySnapshot: PolicySnapshot? = null,
) {
    val balances = java.util.List.copyOf(balances)
    val feeRevenueByAsset = Collections.unmodifiableMap(LinkedHashMap(feeRevenueByAsset))
    val usedBalances = java.util.List.copyOf(usedBalances)
    val preparations = java.util.List.copyOf(preparations)
    val accounts = java.util.List.copyOf(accounts)
    val liveOrders = java.util.List.copyOf(liveOrders)
    val inbox = immutableRequestInbox(inbox)
    val markets =
        Collections.unmodifiableList(
            markets.map {
                it.copy(pendingAdmissionSequences = java.util.List.copyOf(it.pendingAdmissionSequences))
            },
        )
}
