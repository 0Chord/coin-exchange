package com.exchange.core.settlement

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan

internal class SingleFillSettlement(
    private val fillCalculator: OrderFillSettlementCalculator,
    private val ledgerTransactions: SettlementLedgerTransactions,
    private val validation: SettlementValidation,
) {
    fun calculateDirect(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        fill: DirectFill,
    ): OrderSettlementCandidate {
        val trade = fill.execution
        val maker = fill.maker
        val makerMarket = validation.makerMarket(market, fill.makerMarket)
        val taker = fill.taker
        val balances = fill.balances
        validation.validateExecution(order, trade)
        require(maker.orderId == trade.makerOrderId && taker.orderId == trade.takerOrderId)
        require(maker.userId != taker.userId)
        validation.validateSingleReservations(order, market, makerMarket, maker, taker)

        val makerHold = checkedBalance(maker.userId, maker.assetId, balances)
        val makerCreditAsset = maker.side.settlementCreditAsset(market)
        val makerCredit = checkedBalance(maker.userId, makerCreditAsset, balances)
        val takerHold = checkedBalance(taker.userId, taker.assetId, balances)
        val takerCreditAsset = taker.side.settlementCreditAsset(market)
        val takerCredit = checkedBalance(taker.userId, takerCreditAsset, balances)
        val makerUnrelatedHold = validation.unrelatedHoldAt(makerHold, maker.remainingAmount.value)
        val takerUnrelatedHold = validation.unrelatedHoldAt(takerHold, taker.remainingAmount.value)

        return calculateSingleCandidate(
            order,
            market,
            makerMarket,
            trade,
            maker,
            taker,
            fill.ledgerMode,
            fill.expectedTakerFee,
        ) { makerPlan, takerPlan ->
            val changes = ArrayList<BalanceChange>(4)
            appendSingleBalanceChanges(makerMarket, maker, makerPlan, makerHold, makerCredit, makerUnrelatedHold, changes)
            appendSingleBalanceChanges(market, taker, takerPlan, takerHold, takerCredit, takerUnrelatedHold, changes)
            changes
        }
    }

    /** 한 체결의 두 예약은 반대 방향이므로 같은 사용자여도 서로 다른 자산에 묶인다. */
    fun calculateSingle(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        trade: SettlementExecution,
        initialReservations: Map<TradingOrderKey, OrderReservation>,
        initialBalances: Map<TradingBalanceKey, Balance>,
        makerMarkets: Map<TradingOrderKey, MarketDefinition>,
    ): OrderSettlementCandidate {
        val key = TradingOrderKey(market.marketId, trade.makerOrderId)
        val makerMarket = validation.makerMarket(market, makerMarkets[key])
        val maker =
            requireNotNull(
                initialReservations[key],
            ) { "settlement reservation is missing" }
        val taker =
            requireNotNull(
                initialReservations[TradingOrderKey(market.marketId, trade.takerOrderId)],
            ) { "settlement reservation is missing" }
        validation.validateSingleReservations(order, market, makerMarket, maker, taker)
        val makerKey = balanceKeyOf(maker)
        val takerKey = balanceKeyOf(taker)
        val makerUnrelatedHold = validation.unrelatedHoldAt(balanceAt(initialBalances, makerKey), maker.remainingAmount.value)
        val takerUnrelatedHold = validation.unrelatedHoldAt(balanceAt(initialBalances, takerKey), taker.remainingAmount.value)

        return calculateSingleCandidate(order, market, makerMarket, trade, maker, taker) { makerPlan, takerPlan ->
            val workingBalances = SingleBalanceSlots(initialBalances)
            accumulateSingle(makerMarket, maker, makerPlan, makerKey, makerUnrelatedHold, workingBalances)
            accumulateSingle(market, taker, takerPlan, takerKey, takerUnrelatedHold, workingBalances)
            workingBalances.changes()
        }
    }

    private inline fun calculateSingleCandidate(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        makerMarket: MarketDefinition,
        trade: SettlementExecution,
        maker: OrderReservation,
        taker: OrderReservation,
        ledgerMode: SingleFillLedgerMode = SingleFillLedgerMode.MATERIALIZE,
        expectedTakerFee: Amount? = null,
        balanceChanges: (OrderFillSettlementPlan, OrderFillSettlementPlan) -> List<BalanceChange>,
    ): OrderSettlementCandidate {
        validation.validateTrade(trade, maker, taker)
        val makerPlan = fillCalculator.calculate(makerMarket, maker, trade.price, trade.quantity, LiquidityRole.MAKER)
        val takerPlan = fillCalculator.calculate(market, taker, trade.price, trade.quantity, LiquidityRole.TAKER)
        require(expectedTakerFee == null || takerPlan.actualFeeAmount == expectedTakerFee) { "market fee proof differs" }
        val changes = balanceChanges(makerPlan, takerPlan)
        val feeProof =
            if (ledgerMode == SingleFillLedgerMode.MATERIALIZE) {
                null
            } else {
                ledgerTransactions.proveSingleFillFee(
                    market,
                    trade.engineSequence,
                    maker,
                    makerPlan,
                    taker,
                    takerPlan,
                    trade.ledgerTransactionId,
                )
            }
        val proof: SingleFillProof?
        val settlements: List<FillSettlement>
        if (feeProof == null) {
            proof = null
            val transaction =
                ledgerTransactions.create(
                    market,
                    trade.engineSequence,
                    maker,
                    makerPlan,
                    taker,
                    takerPlan,
                    trade.ledgerTransactionId,
                    trade.occurredAt,
                )
            settlements = java.util.List.of(FillSettlement(trade, makerPlan, takerPlan, transaction))
        } else {
            val deferred =
                if (ledgerMode == SingleFillLedgerMode.DEFER) {
                    ProvedSingleFillLedger(ledgerTransactions, market, trade, maker, makerPlan, taker, takerPlan)
                } else {
                    null
                }
            proof = SingleFillProof(feeProof, deferred)
            settlements = emptyList()
        }
        return OrderSettlementCandidate(
            order,
            market,
            settlements,
            changes,
            java.util.List.of(
                ReservationChange(maker, makerPlan.updatedReservation),
                ReservationChange(taker, takerPlan.updatedReservation),
            ),
            proof,
        )
    }

    private fun checkedBalance(
        userId: UserId,
        assetId: AssetId,
        balances: SettlementBalanceLookup,
    ): Balance {
        val balance = balances.balanceFor(userId, assetId)
        check(balance.userId == userId && balance.assetId == assetId) { "settlement balance key differs" }
        return balance
    }

    private fun appendSingleBalanceChanges(
        market: MarketDefinition,
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
        previousHold: Balance,
        previousCredit: Balance,
        unrelatedHold: Long,
        changes: MutableList<BalanceChange>,
    ) {
        validation.validatePlan(market, reservation, plan)
        val nextHold = applySettlementHold(previousHold, plan)
        if (previousHold != nextHold) changes.add(BalanceChange(previousHold, nextHold))
        if (!plan.creditAmount.isZero()) {
            val nextCredit = previousCredit.credit(plan.creditAmount)
            changes.add(BalanceChange(previousCredit, nextCredit))
        }
        validation.validateRemainingHold(reservation, plan, nextHold.hold.value, unrelatedHold)
    }

    private fun accumulateSingle(
        market: MarketDefinition,
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
        key: TradingBalanceKey,
        unrelatedHold: Long,
        balances: SingleBalanceSlots,
    ) {
        validation.validatePlan(market, reservation, plan)
        val nextHold = balances.consume(key, plan)
        if (!plan.creditAmount.isZero()) balances.credit(TradingBalanceKey(reservation.userId, plan.creditAssetId), plan.creditAmount)
        validation.validateRemainingHold(reservation, plan, nextHold, unrelatedHold)
    }

    /** maker의 예약·수취, taker의 예약·수취에 해당하는 최대 네 키만 첫 변경 순서로 보관한다. */
    private class SingleBalanceSlots(
        private val initial: Map<TradingBalanceKey, Balance>,
    ) {
        private class Slot(
            val key: TradingBalanceKey,
            val previous: Balance,
            var current: Balance,
        )

        private val slots = ArrayList<Slot>(4)

        fun consume(
            key: TradingBalanceKey,
            plan: OrderFillSettlementPlan,
        ): Long {
            val slot = slot(key)
            slot.current = applySettlementHold(slot.current, plan)
            return slot.current.hold.value
        }

        fun credit(
            key: TradingBalanceKey,
            amount: Amount,
        ) {
            val slot = slot(key)
            slot.current = slot.current.credit(amount)
        }

        fun changes(): List<BalanceChange> =
            slots.mapNotNull { slot ->
                if (slot.previous == slot.current) null else BalanceChange(slot.previous, slot.current)
            }

        private fun slot(key: TradingBalanceKey): Slot {
            for (slot in slots) if (slot.key == key) return slot
            check(slots.size < 4) { "single settlement has more than four balance keys" }
            val previous = initial[key] ?: Balance(key.userId, key.assetId, Amount.ZERO, Amount.ZERO)
            val slot = Slot(key, previous, previous)
            slots.add(slot)
            return slot
        }
    }
}
