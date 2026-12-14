package com.exchange.core.trading.funding.state

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.execution.TradingIncident
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.TradingRequestInbox
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.tradingTextBytes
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
    val settlementChecks = FundsBalanceValidation(balances, liveByOrder, feeRevenue, feeRevenueBitLimit)
    var lastAdmissionSequence = 0L
    var lastPreparationSequence = 0L
    var preparationBytes = 0L
    var pendingCount = 0

    override fun balanceFor(
        userId: UserId,
        assetId: AssetId,
    ): Balance = checkNotNull(balances[TradingBalanceKey(userId, assetId)]) { "participant balance capacity was not reserved" }

    fun admissionSlot(
        userId: UserId,
        market: MarketDefinition,
        side: Side,
    ): AdmissionSlot? {
        val progress = markets.getValue(market.marketId)
        if (!hasOrderCapacity(progress)) return null
        val reservedKey = TradingBalanceKey(userId, market.reservationAsset(side))
        val newCreditKey = TradingBalanceKey(userId, market.settlementCreditAsset(side)).takeUnless { it in balances }
        val previous = balances[reservedKey]
        val requiredKeys = (if (previous == null) 1 else 0) + (if (newCreditKey == null) 0 else 1)
        if (!hasAccountCapacity(userId, requiredKeys)) return null

        return AdmissionSlot(
            progress,
            Math.addExact(lastAdmissionSequence, 1L),
            Math.addExact(progress.lastAssigned, 1L),
            reservedKey,
            newCreditKey,
            previous ?: Balance(userId, reservedKey.assetId, Amount.ZERO, Amount.ZERO),
        )
    }

    private fun hasOrderCapacity(progress: BoundedMarketProgress): Boolean {
        val limits = manifest.limits
        return liveBySequence.size < limits.maxActiveOrders && progress.activeCount < limits.maxMarketActiveOrders &&
            pendingCount < limits.maxPendingOrders && progress.pending.size < limits.maxMarketPendingOrders
    }

    private fun hasAccountCapacity(
        userId: UserId,
        requiredKeys: Int,
    ): Boolean =
        requiredKeys <= manifest.limits.maxBalanceKeys - balances.size &&
            (userId in accounts || accounts.size < manifest.limits.maxAccounts)

    fun recordAdmission(
        slot: AdmissionSlot,
        live: BoundedLiveOrder,
        nextBalance: Balance,
    ) {
        val progress = slot.progress
        accounts.add(live.order.userId)
        slot.newCreditKey?.let { balances[it] = Balance(it.userId, it.assetId, Amount.ZERO, Amount.ZERO) }
        balances[slot.reservedKey] = nextBalance
        liveBySequence[live.admissionSequence] = live
        liveByOrder[live.order.marketId to live.order.orderId] = live
        progress.pending.addLast(live)
        progress.activeCount++
        pendingCount++
        progress.lastAssigned = live.marketAdmissionSequence
        lastAdmissionSequence = live.admissionSequence
    }

    fun finishPending(
        progress: BoundedMarketProgress,
        live: BoundedLiveOrder,
    ) {
        check(progress.pending.removeFirst() === live)
        pendingCount--
        progress.executedThrough = live.marketAdmissionSequence
    }

    fun removeActive(
        key: Pair<MarketId, OrderId>,
        live: BoundedLiveOrder,
        progress: BoundedMarketProgress,
    ) {
        check(liveByOrder.remove(key) === live)
        check(liveBySequence.remove(live.admissionSequence) === live)
        progress.activeCount--
    }

    fun preparationBytes(opening: OpeningBalance): Long =
        128L + tradingTextBytes(opening.preparationId) + tradingTextBytes(opening.userId.value) + tradingTextBytes(opening.assetId.value)
}
