package com.exchange.core.trading.funding.state

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.execution.TradingIncident
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.TradingRequestInbox
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.settlement.SettlementBalanceLookup
import java.math.BigInteger

/** 금융 소유자만 접근하는 가변 현재 상태다. */
internal class BoundedTradingData(
    val manifest: TradingClusterManifest,
) : SettlementBalanceLookup {
    var lifecycle = TradingLifecycle.RUNNING
    var incident: TradingIncident? = null
    val contexts = manifest.markets.associateBy { it.market.marketId }
    val assets = manifest.markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.toSet()
    val accounts = linkedSetOf<UserId>()
    val balances = linkedMapOf<TradingBalanceKey, Balance>()
    val preparations = linkedMapOf<String, OpeningBalanceResult>()
    val feeRevenue = linkedMapOf<AssetId, BigInteger>()
    val feeRevenueBitLimit =
        BigInteger
            .valueOf(manifest.limits.maxBalanceKeys.toLong())
            .multiply(BigInteger.valueOf(Long.MAX_VALUE))
            .bitLength()
    val liveBySequence = linkedMapOf<Long, BoundedLiveOrder>()
    val liveByOrder = hashMapOf<Pair<MarketId, OrderId>, BoundedLiveOrder>()
    val markets = manifest.markets.associate { it.market.marketId to BoundedMarketProgress() }
    val inbox = TradingRequestInbox(manifest.limits)
    var lastAdmissionSequence = 0L
    var lastPreparationSequence = 0L
    var preparationBytes = 0L
    var pendingCount = 0

    override fun balanceFor(
        userId: UserId,
        assetId: AssetId,
    ): Balance = checkNotNull(balances[TradingBalanceKey(userId, assetId)]) { "participant balance capacity was not reserved" }
}
