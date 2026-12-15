package com.exchange.core.trading.funding.state

import com.exchange.core.common.AssetId
import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey
import com.exchange.core.trading.request.execution.TradingExecutionPhase
import com.exchange.core.trading.request.execution.TradingInvariantReason
import com.exchange.core.trading.request.execution.validateBoundedStage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.orderKeyOf
import java.math.BigInteger

internal class FundsBalanceValidation(
    private val balances: Map<TradingBalanceKey, Balance>,
    private val liveByOrder: Map<TradingOrderKey, BoundedLiveOrder>,
    private val feeRevenue: Map<AssetId, BigInteger>,
    private val feeRevenueBitLimit: Int,
) {
    fun participantBalances(
        reservations: List<OrderReservation>,
        market: MarketDefinition,
    ): List<Balance> {
        val keys = linkedSetOf<TradingBalanceKey>()
        for (reservation in reservations) {
            keys.add(TradingBalanceKey(reservation.userId, market.baseAssetId))
            keys.add(TradingBalanceKey(reservation.userId, market.quoteAssetId))
        }
        return keys.map { checkNotNull(balances[it]) { "participant balance capacity was not reserved" } }
    }

    fun validateSettlementCurrent(settlement: OrderSettlementCandidate) {
        for (change in settlement.balanceChanges) {
            check(balances[TradingBalanceKey(change.previous.userId, change.previous.assetId)] == change.previous)
        }
        for (change in settlement.reservationChanges) {
            check(liveByOrder[orderKeyOf(change.previous)]?.reservation == change.previous)
        }
    }

    fun validateParticipantBalances(
        order: OrderAdmissionInput,
        reservation: OrderReservation,
        context: TradingMarketContext,
    ) {
        val baseKey = TradingBalanceKey(order.userId, context.market.baseAssetId)
        val quoteKey = TradingBalanceKey(order.userId, context.market.quoteAssetId)
        val base = checkNotNull(balances[baseKey]) { "participant balance capacity was not reserved" }
        val quote = checkNotNull(balances[quoteKey]) { "participant balance capacity was not reserved" }
        check(base.userId == baseKey.userId && base.assetId == baseKey.assetId)
        check(quote.userId == quoteKey.userId && quote.assetId == quoteKey.assetId)
        val reserved = if (order.side == Side.BUY) quote else base
        check(reserved.hold >= reservation.remainingAmount)
    }

    fun prepareFeeRevenue(
        settlement: OrderSettlementCandidate,
        feeAsset: AssetId,
    ): BigInteger? {
        val fills = settlement.settlements
        val transactionIds = if (fills.size > 1) HashSet.newHashSet<String>(fills.size) else null
        val eventIds = if (fills.size > 1) HashSet.newHashSet<String>(fills.size) else null
        return validateBoundedStage(TradingInvariantReason.FEE_REVENUE_INVALID, TradingExecutionPhase.RESULT_VALIDATION) {
            var feeDelta = BigInteger.ZERO
            var ledgerRevenue = BigInteger.ZERO
            for (fill in fills) {
                if (transactionIds != null && eventIds != null) {
                    check(transactionIds.add(fill.transaction.ledgerTransactionId) && eventIds.add(fill.transaction.sourceEventId))
                }
                check(fill.makerPlan.feeAssetId == feeAsset && fill.takerPlan.feeAssetId == feeAsset)
                feeDelta =
                    feeDelta
                        .add(BigInteger.valueOf(fill.makerPlan.actualFeeAmount.value))
                        .add(BigInteger.valueOf(fill.takerPlan.actualFeeAmount.value))
                for (posting in fill.transaction.postings) {
                    if (LedgerAccounts.isFeeRevenue(posting.accountId, posting.assetId)) {
                        check(posting.assetId == feeAsset && posting.side == LedgerPostingSide.CREDIT)
                        ledgerRevenue = ledgerRevenue.add(BigInteger.valueOf(posting.amount.value))
                    }
                }
            }
            check(feeDelta == ledgerRevenue) { "fee delta differs from ledger revenue" }
            if (fills.isEmpty()) {
                null
            } else {
                nextFeeRevenue(feeAsset, feeDelta)
            }
        }
    }

    fun provedFeeRevenue(
        asset: AssetId,
        amount: Long,
    ): BigInteger? =
        validateBoundedStage(TradingInvariantReason.FEE_REVENUE_INVALID, TradingExecutionPhase.RESULT_VALIDATION) {
            nextFeeRevenue(asset, BigInteger.valueOf(amount))
        }

    private fun nextFeeRevenue(
        asset: AssetId,
        delta: BigInteger,
    ): BigInteger? {
        val next = (feeRevenue[asset] ?: BigInteger.ZERO).add(delta)
        check(next.signum() >= 0 && next.bitLength() <= feeRevenueBitLimit)
        return if (next.signum() != 0) next else null
    }

    fun validateResultConservation(
        settlement: OrderSettlementCandidate,
        feeAsset: AssetId,
        nextFee: BigInteger?,
        provedFee: Long? = null,
    ) {
        val market = settlement.market
        if (feeAsset != market.quoteAssetId) return validateResultConservationWithBigInteger(settlement, feeAsset, nextFee)

        var baseDelta = 0L
        var quoteDelta = 0L
        try {
            val changes = settlement.balanceChanges
            for (index in changes.indices) {
                val change = changes[index]
                val before = Math.addExact(change.previous.available.value, change.previous.hold.value)
                val after = Math.addExact(change.next.available.value, change.next.hold.value)
                val delta = Math.subtractExact(after, before)
                when (change.next.assetId) {
                    market.baseAssetId -> baseDelta = Math.addExact(baseDelta, delta)
                    market.quoteAssetId -> quoteDelta = Math.addExact(quoteDelta, delta)
                    else -> return validateResultConservationWithBigInteger(settlement, feeAsset, nextFee)
                }
            }
            if (provedFee != null) {
                quoteDelta = Math.addExact(quoteDelta, provedFee)
            } else if (nextFee != null) {
                val previous = feeRevenue[feeAsset] ?: BigInteger.ZERO
                val delta = Math.subtractExact(nextFee.longValueExact(), previous.longValueExact())
                quoteDelta = Math.addExact(quoteDelta, delta)
            }
        } catch (_: ArithmeticException) {
            return validateResultConservationWithBigInteger(settlement, feeAsset, nextFee)
        }
        require(baseDelta == 0L && quoteDelta == 0L) { "result financial conservation differs" }
    }

    private fun validateResultConservationWithBigInteger(
        settlement: OrderSettlementCandidate,
        feeAsset: AssetId,
        nextFee: BigInteger?,
    ) {
        val deltas = linkedMapOf<AssetId, BigInteger>()
        for (change in settlement.balanceChanges) {
            val before =
                BigInteger
                    .valueOf(
                        change.previous.available.value,
                    ).add(BigInteger.valueOf(change.previous.hold.value))
            val after =
                BigInteger
                    .valueOf(change.next.available.value)
                    .add(BigInteger.valueOf(change.next.hold.value))
            deltas[change.next.assetId] = (deltas[change.next.assetId] ?: BigInteger.ZERO).add(after.subtract(before))
        }
        if (nextFee != null) {
            val previous = feeRevenue[feeAsset] ?: BigInteger.ZERO
            deltas[feeAsset] = (deltas[feeAsset] ?: BigInteger.ZERO).add(nextFee.subtract(previous))
        }
        require(deltas.values.all { it.signum() == 0 }) { "result financial conservation differs" }
    }
}
